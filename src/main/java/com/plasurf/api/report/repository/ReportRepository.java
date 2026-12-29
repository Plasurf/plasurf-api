package com.plasurf.api.report.repository;

import com.plasurf.api.infra.storage.EvidencePhoto;
import com.plasurf.api.report.dto.ReportReceipt;
import com.plasurf.api.report.entity.ReportSubmission;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 신고와 스냅샷의 쓰기, 쓰기 전에 거는 잠금, 채택되지 않은 사본의 삭제 작업. 근거: plasurf-docs design/data-model.md reports, report_snapshots, media_deletion_jobs */
@Repository
@RequiredArgsConstructor
public class ReportRepository {

    private static final String FIND_ACCOUNT = "SELECT account_id FROM profiles WHERE id = ?";
    /** 탈퇴 예약(FOR UPDATE)만 커밋까지 기다리게 한다. 로그인(KEY SHARE)과 회원의 다른 쓰기(NO KEY UPDATE)는 막지 않는다(MemberLocks). */
    private static final String HOLD_ACCOUNTS = "SELECT id FROM accounts WHERE id IN (?, ?) ORDER BY id FOR KEY SHARE";
    /**
     * 차단, 공개 설정 변경, 프로필 수정과 삭제가 거는 NO KEY UPDATE와 부딪히고, 다른 신고와 글, 기록 쓰기(KEY SHARE)는 막지 않는다.
     * 순서는 관계 작업(FollowRepository.lockPair)과 같은 ID 오름차순이다.
     */
    private static final String HOLD_PROFILES = "SELECT id FROM profiles WHERE id IN (?, ?) ORDER BY id FOR SHARE";
    /** 팔로우 해제와 친한 친구 해제는 프로필을 잠그지 않고 이 행만 지우거나 바꾼다. 비공개 프로필과 친한 친구 공개의 열람 근거라 따로 잡는다. */
    private static final String HOLD_FOLLOWS = "SELECT 1 FROM follows WHERE (follower_profile_id = ? AND followed_profile_id = ?) "
            + "OR (follower_profile_id = ? AND followed_profile_id = ?) FOR SHARE";
    /**
     * 이미 있으면 바꾸지 않고(WHERE false) 그 행을 잠그기만 한다. 다른 트랜잭션이 같은 스냅샷을 넣는 중이면 고유 키에서 그 커밋을 기다린다.
     * DO NOTHING이 아닌 이유: 행을 잠그지 않아, 이어서 읽거나 신고를 넣기 전에 보관 기한 정리가 스냅샷을 지울 수 있다(data-model report_snapshots
     * "공유 스냅샷을 연결할 때는 삭제와 경합하지 않도록 보호한다").
     */
    private static final String INSERT_SNAPSHOT = "INSERT INTO report_snapshots AS s (id, target_type, target_id, target_version, payload, "
            + "created_at) VALUES (uuidv7(), ?, ?, ?, ?::jsonb, ?) ON CONFLICT (target_type, target_id, target_version) "
            + "DO UPDATE SET created_at = s.created_at WHERE false";
    private static final String FIND_SNAPSHOT = "SELECT id FROM report_snapshots WHERE target_type = ? AND target_id = ? AND target_version = ?";
    /** 정리가 스냅샷을 지우지 못하게 한다. 이유는 INSERT_SNAPSHOT과 같다. 지우는 중이면 커밋을 기다렸다가 없는 것으로 본다. */
    private static final String HOLD_SNAPSHOT = FIND_SNAPSHOT + " FOR KEY SHARE";
    /** 기존 신고는 바꾸지 않고 잠그기만 한다. 이유는 INSERT_SNAPSHOT과 같다. */
    private static final String INSERT_REPORT = "INSERT INTO reports AS r (id, snapshot_id, owner_profile_id_at_report, "
            + "owner_account_id_at_report, reporter_profile_id, reason_code, description, created_at, retain_until) "
            + "VALUES (uuidv7(), ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (reporter_profile_id, snapshot_id) "
            + "DO UPDATE SET retain_until = r.retain_until WHERE false RETURNING id, created_at";
    private static final String FIND_REPORT = "SELECT id, created_at FROM reports WHERE reporter_profile_id = ? AND snapshot_id = ?";

    /** 사본은 회원 파일이 아니라 증빙이라 owner_profile_id를 비운다. 채우면 계정 파기의 파일 작업에 섞인다. */
    private static final String QUEUE_DELETION = "INSERT INTO media_deletion_jobs (id, bucket_code, object_key, object_version, status, "
            + "attempt_count, created_at, updated_at) VALUES (uuidv7(), 'evidence', ?, ?, 'QUEUED', 0, ?, ?)";

    /**
     * @param id 커밋까지 지워지지 않는 스냅샷
     * @param created 이 트랜잭션이 넣었는지. 거짓이면 다른 신고가 넣은 것이고, 넘긴 payload는 쓰이지 않았다
     */
    public record HeldSnapshot(UUID id, boolean created) {
    }

    private final JdbcTemplate jdbc;

    /** 프로필의 소유 계정. 바뀌지 않는다. */
    public Optional<UUID> findAccountOf(UUID profileId) {
        return jdbc.queryForList(FIND_ACCOUNT, UUID.class, profileId).stream().findFirst();
    }

    public void holdAccounts(UUID first, UUID second) {
        jdbc.queryForList(HOLD_ACCOUNTS, UUID.class, first, second);
    }

    public void holdProfiles(UUID first, UUID second) {
        jdbc.queryForList(HOLD_PROFILES, UUID.class, first, second);
    }

    /** 두 방향의 팔로우. 없으면 아무것도 잠그지 않는다. */
    public void holdFollows(UUID first, UUID second) {
        jdbc.queryForList(HOLD_FOLLOWS, Integer.class, first, second, second, first);
    }

    /** 같은 대상과 버전의 스냅샷이 있으면 만들지 않고 잡는다. */
    public Optional<UUID> holdExistingSnapshot(ReportSubmission submission, long version) {
        return jdbc.queryForList(HOLD_SNAPSHOT, UUID.class, submission.targetType().dbValue(), submission.targetId(), version)
                .stream().findFirst();
    }

    /** 같은 대상과 버전의 스냅샷을 만들거나 있는 것을 잡는다. */
    public HeldSnapshot holdSnapshot(ReportSubmission submission, long version, String payload, Instant now) {
        String type = submission.targetType().dbValue();
        boolean created = jdbc.update(INSERT_SNAPSHOT, type, submission.targetId(), version, payload, utc(now)) == 1;
        return new HeldSnapshot(jdbc.queryForObject(FIND_SNAPSHOT, UUID.class, type, submission.targetId(), version), created);
    }

    /**
     * 스냅샷에 담기지 않은 사본의 파일 삭제를 등록한다. 되돌릴 수 없으므로 접수됐을 수 있는 사본은 넘기지 않는다.
     * 키를 문자열로 받지 않는 이유는 EvidencePhoto에 있다. 한 번에 묶어 보내지 않는 이유: 묶음 실행의 예외 메시지에는 값(객체 키)이 들어간다.
     */
    public void queueDeletion(List<EvidencePhoto> unused, Instant now) {
        for (EvidencePhoto photo : unused) {
            jdbc.update(QUEUE_DELETION, photo.objectKey(), photo.objectVersion(), utc(now), utc(now));
        }
    }

    /** 신고를 넣는다. 같은 프로필이 같은 스냅샷을 이미 신고했으면 그 신고를 돌려준다. 접수 시각은 두 경우가 같도록 저장된 값으로 준다. */
    public ReportReceipt insertOrFind(UUID snapshotId, UUID ownerProfileId, UUID ownerAccountId, UUID reporterId, ReportSubmission submission,
            Instant now, Instant retainUntil) {
        List<ReportReceipt> inserted = jdbc.query(INSERT_REPORT, (rs, row) -> map(rs, false), snapshotId, ownerProfileId, ownerAccountId,
                reporterId, submission.reason().dbValue(), submission.description(), utc(now), utc(retainUntil));
        return inserted.isEmpty() ? jdbc.queryForObject(FIND_REPORT, (rs, row) -> map(rs, true), reporterId, snapshotId) : inserted.getFirst();
    }

    private static ReportReceipt map(ResultSet rs, boolean alreadyReported) throws SQLException {
        return new ReportReceipt(rs.getObject("id", UUID.class), rs.getObject("created_at", OffsetDateTime.class).toInstant(), alreadyReported);
    }

    /** PostgreSQL 드라이버가 Instant를 받지 않아 OffsetDateTime(UTC)으로 넘긴다. */
    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
