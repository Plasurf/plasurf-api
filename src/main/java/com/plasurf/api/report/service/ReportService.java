package com.plasurf.api.report.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.report.dto.ReportReceipt;
import com.plasurf.api.report.entity.ReportSubmission;
import com.plasurf.api.report.entity.ReportTargetType;
import com.plasurf.api.report.entity.ReportedContent;
import com.plasurf.api.report.repository.ReportRepository;
import com.plasurf.api.report.repository.ReportTargetReader;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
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

    private final Map<ReportTargetType, ReportTargetReader> readers;
    private final ReportRepository reportRepository;
    private final MemberPrincipalResolver memberPrincipalResolver;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public ReportService(List<ReportTargetReader> readers, ReportRepository reportRepository, MemberPrincipalResolver memberPrincipalResolver,
            JsonMapper jsonMapper, Clock clock) {
        this.readers = readers.stream().collect(Collectors.toMap(ReportTargetReader::type, Function.identity()));
        this.reportRepository = reportRepository;
        this.memberPrincipalResolver = memberPrincipalResolver;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    /**
     * 검사 순서: 볼 수 있는가(404) → 자기 신고(403) → 버전(409) → 사진(503). 볼 수 없는 대상에는 버전이 맞는지 드러내지 않는다.
     * 자기 신고는 계정이 아니라 작성 프로필로 비교한다. 같은 계정의 다른 프로필은 신고할 수 있다(design/api/social.md "신고 접수").
     * 작성 프로필은 바뀌지 않아 잠그기 전에 한 번만 본다. 거절할 요청은 잠금을 잡지 않는다.
     * 열람을 두 번 보는 이유: 잠그기 전에는 볼 수 없는 대상의 소유자를 이 요청이 기다리게 하지 않으려고, 잠근 뒤에는 기다리는 사이 커밋된 삭제,
     * 차단, 비공개 전환을 반영하려고 본다. 잠근 뒤의 판정은 커밋까지 유지된다.
     *
     * @throws ApiException 404 NOT_FOUND, 403 FORBIDDEN, 409 REPORT_CONTENT_CHANGED, 503 SERVICE_UNAVAILABLE, 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE
     */
    @Transactional
    public ReportReceipt submit(MemberPrincipal member, ReportSubmission submission) {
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
        content.requireNoPhotos();

        // 보관 기한은 잠금을 기다린 뒤의 접수 시각부터 센다.
        Instant now = clock.instant();
        UUID snapshotId = reportRepository.holdSnapshot(submission, content.version(), payload(content), now);
        return reportRepository.insertOrFind(snapshotId, ownerId, ownerAccountId, reporterId, submission, now, now.plus(RETENTION));
    }

    private static void requireVisible(ReportTargetReader reader, UUID viewerId, UUID targetId) {
        if (!reader.isVisible(viewerId, targetId)) {
            throw notFound();
        }
    }

    /** 사진이 붙은 대상은 여기까지 오지 않아 photos가 늘 비어 있다(ReportedContent.requireNoPhotos). */
    private String payload(ReportedContent content) {
        return jsonMapper.writeValueAsString(Map.of("schemaVersion", SCHEMA_VERSION, "content", content.content(), "photos", List.of()));
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND);
    }
}
