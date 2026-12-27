package com.plasurf.api.report.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.infra.storage.EvidencePhoto;
import com.plasurf.api.infra.storage.EvidencePhotos;
import com.plasurf.api.infra.storage.EvidencePhotos.CopyFailedException;
import com.plasurf.api.report.dto.ReportReceipt;
import com.plasurf.api.report.entity.ReportSubmission;
import com.plasurf.api.report.entity.ReportTargetType;
import com.plasurf.api.report.entity.ReportedContent;
import com.plasurf.api.report.repository.ReportRepository;
import com.plasurf.api.report.repository.ReportRepository.HeldSnapshot;
import com.plasurf.api.report.repository.ReportTargetReader;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 신고 접수. 본문의 400은 컨트롤러가 마쳤다. 접수는 대상의 상태, 노출, 알림을 바꾸지 않는다.
 * 근거: plasurf-docs design/api/social.md "신고 접수", design/data-lifecycle.md "신고 접수와 증빙 정리", design/data-model.md reports,
 *       report_snapshots, policies/product-policy.md "신고와 관리자 조치"
 *
 * 잠금 순서: 계정(ID순) → 프로필(ID순) → 두 프로필의 팔로우 → 대상 행 → 스냅샷 → 신고. 대상 수정과 삭제(계정 → 프로필 → 글, 기록), 관계 변경
 * (프로필 → 팔로우)과 같은 방향이라 서로 기다리는 고리가 생기지 않는다. 그쪽 잠금은 바꾸지 않았다.
 * 주의: 관리자의 노출 제한은 다른 레포가 쓰고 맞물릴 잠금이 정해져 있지 않아 줄을 세우지 못한다. 판정 직후에 커밋된 제한은 보지 못한다.
 */
@Service
public class ReportService {

    /** 근거: plasurf-docs design/data-model.md reports.retain_until(접수 후 90일) */
    static final Duration RETENTION = Duration.ofDays(90);
    /** 증빙 형식의 버전. 대상의 콘텐츠 버전과 다르다(data-model report_snapshots). payload의 모양을 바꾸면 올린다. */
    static final int SCHEMA_VERSION = 1;
    /**
     * 복사를 시작한 뒤 이 사본으로 접수를 확정할 수 있는 시간. 근거: plasurf-docs design/data-lifecycle.md "신고 접수와 증빙 정리".
     * 이유: worker가 만든 지 1시간이 지난 미연결 사본을 지운다. 그 사본을 나중에 스냅샷에 연결하면 증빙이 없는 신고가 된다.
     */
    static final Duration SAVE_WINDOW = Duration.ofMinutes(1);

    private static final Logger log = LoggerFactory.getLogger(ReportService.class);

    private sealed interface Outcome {
    }

    private record Accepted(ReportReceipt receipt) implements Outcome {
    }

    /** 아무것도 저장하지 않았다. 이 사진들을 복사한 뒤 다시 접수한다. */
    private record PhotosNeeded(List<String> mediaKeys) implements Outcome {
    }

    /** 커밋까지 바뀌지 않게 잠근 대상 */
    private record Target(UUID ownerId, UUID ownerAccountId, ReportedContent content) {
    }

    private final Map<ReportTargetType, ReportTargetReader> readers;
    private final ReportRepository reportRepository;
    private final MemberPrincipalResolver memberPrincipalResolver;
    private final EvidencePhotos evidencePhotos;
    private final TransactionTemplate transaction;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public ReportService(List<ReportTargetReader> readers, ReportRepository reportRepository, MemberPrincipalResolver memberPrincipalResolver,
            EvidencePhotos evidencePhotos, PlatformTransactionManager transactionManager, JsonMapper jsonMapper, Clock clock) {
        this.readers = readers.stream().collect(Collectors.toMap(ReportTargetReader::type, Function.identity()));
        this.reportRepository = reportRepository;
        this.memberPrincipalResolver = memberPrincipalResolver;
        this.evidencePhotos = evidencePhotos;
        this.transaction = new TransactionTemplate(transactionManager);
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    /**
     * 사진이 없거나 같은 버전의 스냅샷이 있으면 트랜잭션 하나로 끝난다. 증빙 사진이 새로 필요하면 트랜잭션을 끝내고 복사한 뒤, 모든 확인과
     * 잠금을 처음부터 다시 해 저장한다. 복사하는 동안 DB 연결과 잠금을 잡지 않으려는 것이다.
     *
     * @throws ApiException 404 NOT_FOUND, 403 FORBIDDEN, 409 REPORT_CONTENT_CHANGED, 503 SERVICE_UNAVAILABLE, 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE
     */
    public ReportReceipt submit(MemberPrincipal member, ReportSubmission submission) {
        return switch (transaction.execute(status -> acceptOrFindPhotos(member, submission))) {
            case Accepted accepted -> accepted.receipt();
            case PhotosNeeded needed -> submitWithCopies(member, submission, needed.mediaKeys());
        };
    }

    private ReportReceipt submitWithCopies(MemberPrincipal member, ReportSubmission submission, List<String> mediaKeys) {
        Instant copyingSince = clock.instant();
        List<EvidencePhoto> copies;
        try {
            copies = evidencePhotos.copy(mediaKeys);
        } catch (CopyFailedException e) {
            log.atLevel(e.needsAttention() ? Level.ERROR : Level.WARN).log("신고 증빙 사진을 복사하지 못했다: reason={} photos={} leftovers={}",
                    e.reason(), mediaKeys.size(), e.leftovers().size());
            discard(e.leftovers());
            throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        AtomicBoolean committing = new AtomicBoolean();
        try {
            return transaction.execute(status -> {
                ReportReceipt receipt = acceptWithCopies(member, submission, copies, copyingSince);
                committing.set(true);
                return receipt;
            });
        } catch (RuntimeException | Error e) {
            // 순서 주의: 커밋을 시작한 뒤의 실패는 접수됐을 수 있다. 그때 등록하면 접수된 신고의 증빙이 지워진다.
            // 남은 사본은 worker가 스냅샷에 연결되지 않은 것을 확인하고 지운다(data-lifecycle "신고 접수와 증빙 정리").
            if (committing.get()) {
                log.error("신고의 커밋 결과를 확인하지 못해 증빙 사본을 그대로 둔다: copies={} exception={}", copies.size(), e.getClass().getName());
            } else {
                discard(copies);
            }
            throw e;
        }
    }

    /**
     * 채택되지 않은 사본의 삭제를 따로 커밋한다. 전제조건: 이 사본을 담은 스냅샷이 커밋되지 않은 것이 확실하다.
     * 실패해도 원래 오류를 응답하도록 예외를 던지지 않는다. 놓친 사본은 worker가 정리한다.
     */
    private void discard(List<EvidencePhoto> copies) {
        if (copies.isEmpty()) {
            return;
        }
        try {
            transaction.executeWithoutResult(status -> reportRepository.queueDeletion(copies, clock.instant()));
        } catch (RuntimeException e) {
            log.error("쓰지 않은 증빙 사본의 삭제를 등록하지 못했다: copies={} exception={}", copies.size(), e.getClass().getName());
        }
    }

    private Outcome acceptOrFindPhotos(MemberPrincipal member, ReportSubmission submission) {
        Target target = lockTarget(member, submission);
        Instant now = clock.instant();
        if (target.content().photoKeys().isEmpty()) {
            return new Accepted(insert(member, submission, target, holdSnapshot(submission, target, List.of(), now).id(), now));
        }
        return reportRepository.holdExistingSnapshot(submission, target.content().version())
                .<Outcome>map(snapshotId -> new Accepted(insert(member, submission, target, snapshotId, now)))
                .orElseGet(() -> new PhotosNeeded(target.content().photoKeys()));
    }

    /** 버전이 같으면 사진도 같다. 세 종류 모두 사진이 바뀌면 버전이 오른다. */
    private ReportReceipt acceptWithCopies(MemberPrincipal member, ReportSubmission submission, List<EvidencePhoto> copies,
            Instant copyingSince) {
        Target target = lockTarget(member, submission);
        Instant now = clock.instant();
        HeldSnapshot snapshot = holdSnapshot(submission, target, copies, now);
        // 스냅샷까지 잡은 뒤에 본다. 같은 스냅샷을 넣는 다른 신고를 기다리는 동안에도 시간이 간다.
        if (clock.instant().isAfter(copyingSince.plus(SAVE_WINDOW))) {
            log.warn("신고 증빙 사본의 저장 가능 시간이 지났다: copies={}", copies.size());
            throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        if (!snapshot.created()) {
            reportRepository.queueDeletion(copies, now);
        }
        return insert(member, submission, target, snapshot.id(), now);
    }

    /**
     * 검사 순서: 볼 수 있는가(404) → 자기 신고(403) → 버전(409). 볼 수 없는 대상에는 버전이 맞는지 드러내지 않는다.
     * 자기 신고는 계정이 아니라 작성 프로필로 비교한다. 같은 계정의 다른 프로필은 신고할 수 있다(design/api/social.md "신고 접수").
     * 작성 프로필은 바뀌지 않아 잠그기 전에 한 번만 본다. 거절할 요청은 잠금을 잡지 않는다.
     * 열람을 두 번 보는 이유: 잠그기 전에는 볼 수 없는 대상의 소유자를 이 요청이 기다리게 하지 않으려고, 잠근 뒤에는 기다리는 사이 커밋된 삭제,
     * 차단, 비공개 전환을 반영하려고 본다. 잠근 뒤의 판정은 커밋까지 유지된다.
     */
    private Target lockTarget(MemberPrincipal member, ReportSubmission submission) {
        ReportTargetReader reader = readers.get(submission.targetType());
        UUID reporterId = member.profileId();
        UUID targetId = submission.targetId();
        requireVisible(reader, reporterId, targetId);
        UUID ownerId = reader.findOwnerProfile(targetId).orElseThrow(ReportService::notFound);
        if (ownerId.equals(reporterId)) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        UUID ownerAccountId = reportRepository.findAccountOf(ownerId).orElseThrow(ReportService::notFound);

        reportRepository.holdAccounts(member.accountId(), ownerAccountId);
        reportRepository.holdProfiles(reporterId, ownerId);
        reportRepository.holdFollows(reporterId, ownerId);
        memberPrincipalResolver.recheck(member);
        ReportedContent content = reader.lock(targetId).orElseThrow(ReportService::notFound);
        requireVisible(reader, reporterId, targetId);
        content.requireVersion(submission.version());
        return new Target(ownerId, ownerAccountId, content);
    }

    private HeldSnapshot holdSnapshot(ReportSubmission submission, Target target, List<EvidencePhoto> copies, Instant now) {
        return reportRepository.holdSnapshot(submission, target.content().version(), payload(target.content(), copies), now);
    }

    /** @param now 잠금을 기다린 뒤의 접수 시각. 보관 기한도 여기부터 센다 */
    private ReportReceipt insert(MemberPrincipal member, ReportSubmission submission, Target target, UUID snapshotId, Instant now) {
        return reportRepository.insertOrFind(snapshotId, target.ownerId(), target.ownerAccountId(), member.profileId(), submission, now,
                now.plus(RETENTION));
    }

    private static void requireVisible(ReportTargetReader reader, UUID viewerId, UUID targetId) {
        if (!reader.isVisible(viewerId, targetId)) {
            throw notFound();
        }
    }

    private String payload(ReportedContent content, List<EvidencePhoto> copies) {
        List<Map<String, Object>> photos = copies.stream()
                .map(copy -> Map.<String, Object>of("id", copy.id(), "objectKey", copy.objectKey(), "objectVersion", copy.objectVersion()))
                .toList();
        return jsonMapper.writeValueAsString(Map.of("schemaVersion", SCHEMA_VERSION, "content", content.content(), "photos", photos));
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND);
    }
}
