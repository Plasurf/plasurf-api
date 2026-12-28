package com.plasurf.api.mediaprocessor;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 공용 장소 사진의 반영. 이 테이블에는 크기, 가로, 세로, 형식, 수정 시각이 없어 저장하지 않는다.
 * 근거: plasurf-docs design/data-model.md "place_photo_uploads"
 */
@Repository
@RequiredArgsConstructor
class ProcessedPlacePhotoRepository implements ProcessedImageRepository {

    private static final String FIND = "SELECT display_storage_key, source_storage_key, status FROM place_photo_uploads WHERE id = ?";
    private static final String LOCK = FIND + " FOR NO KEY UPDATE";
    private static final String MARK_READY = "UPDATE place_photo_uploads SET status = 'READY', unattached_expires_at = ?, "
            + "source_storage_key = NULL WHERE id = ?";
    /** 실패한 사진은 장소에 연결할 수 없어 표시용 키도 비운다. */
    private static final String MARK_FAILED = "UPDATE place_photo_uploads SET status = 'FAILED', error_code = ?, source_storage_key = NULL, "
            + "display_storage_key = NULL WHERE id = ?";

    private final JdbcTemplate jdbc;

    @Override
    public Optional<Row> find(UUID id) {
        return query(FIND, id);
    }

    @Override
    public Optional<Row> lock(UUID id) {
        return query(LOCK, id);
    }

    @Override
    public void markReady(UUID id, long sizeBytes, int width, int height, Instant unattachedExpiresAt, Instant now) {
        jdbc.update(MARK_READY, unattachedExpiresAt.atOffset(ZoneOffset.UTC), id);
    }

    @Override
    public void markFailed(UUID id, ConversionResult.Failure failure, Instant now) {
        jdbc.update(MARK_FAILED, failure.name(), id);
    }

    private Optional<Row> query(String sql, UUID id) {
        return jdbc.query(sql, (rs, row) -> new Row(null, rs.getString("display_storage_key"), rs.getString("source_storage_key"),
                rs.getString("status")), id).stream().findFirst();
    }
}
