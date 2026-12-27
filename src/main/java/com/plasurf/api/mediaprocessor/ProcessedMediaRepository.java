package com.plasurf.api.mediaprocessor;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 변환 결과의 반영. 처리기의 DB 계정은 media와 media_deletion_jobs만 다루므로 다른 테이블을 조회하거나 잠그지 않는다.
 * 근거: plasurf-docs design/data-model.md "media", "media_deletion_jobs"
 */
@Repository
@RequiredArgsConstructor
class ProcessedMediaRepository {

    private static final String FIND = "SELECT owner_profile_id, storage_key, source_storage_key, status FROM media WHERE id = ?";
    /** 키가 아닌 열만 바꾸므로 NO KEY UPDATE다. 다른 기록이 이 이미지에 FK로 거는 잠금과 부딪히지 않는다. */
    private static final String LOCK = FIND + " FOR NO KEY UPDATE";
    private static final String MARK_READY = "UPDATE media SET status = 'READY', content_type = 'image/webp', size_bytes = ?, width = ?, "
            + "height = ?, unattached_expires_at = ?, source_storage_key = NULL, updated_at = ? WHERE id = ?";
    private static final String MARK_FAILED = "UPDATE media SET status = 'FAILED', error_code = ?, source_storage_key = NULL, updated_at = ? "
            + "WHERE id = ?";
    /** 회원 파일은 소유 프로필을 기록한다. object_version은 다른 삭제 작업처럼 비운다. */
    private static final String QUEUE_DELETION = "INSERT INTO media_deletion_jobs (id, owner_profile_id, object_key, status, attempt_count, "
            + "created_at, updated_at) VALUES (uuidv7(), ?, ?, 'QUEUED', 0, ?, ?)";

    record Row(UUID ownerProfileId, String storageKey, String sourceStorageKey, String status) {

        boolean pending() {
            return status.equals("PENDING");
        }
    }

    private final JdbcTemplate jdbc;

    Optional<Row> find(UUID id) {
        return query(FIND, id);
    }

    /** 전제조건: 트랜잭션 안에서 부른다. */
    Optional<Row> lock(UUID id) {
        return query(LOCK, id);
    }

    void markReady(UUID id, long sizeBytes, int width, int height, Instant unattachedExpiresAt, Instant now) {
        jdbc.update(MARK_READY, sizeBytes, width, height, unattachedExpiresAt.atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC), id);
    }

    void markFailed(UUID id, ConversionResult.Failure failure, Instant now) {
        jdbc.update(MARK_FAILED, failure.name(), now.atOffset(ZoneOffset.UTC), id);
    }

    void queueDeletion(UUID ownerProfileId, String objectKey, Instant now) {
        jdbc.update(QUEUE_DELETION, ownerProfileId, objectKey, now.atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC));
    }

    private Optional<Row> query(String sql, UUID id) {
        return jdbc.query(sql, (rs, row) -> new Row(rs.getObject("owner_profile_id", UUID.class), rs.getString("storage_key"),
                rs.getString("source_storage_key"), rs.getString("status")), id).stream().findFirst();
    }
}
