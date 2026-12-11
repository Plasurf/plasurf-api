package com.plasurf.api.media.repository;

import com.plasurf.api.media.entity.AttachCandidate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 이미지 연결 전 확인과 연결 표시. 근거: plasurf-docs design/data-model.md media("연결 추가·제거와 미사용 파일 정리는 같은 미디어 행을
 * 잠근 뒤 상태와 참조를 다시 확인한다", "최초 연결이 성공하면 unattached_expires_at을 비운다")
 */
@Repository
@RequiredArgsConstructor
public class MediaAttachmentRepository {

    /**
     * ID 순서로 잠근다: 여러 장을 잠그는 요청끼리 순서가 달라 교착되지 않게 한다. NO KEY UPDATE인 이유: 키가 아닌 열(unattached_expires_at)만
     * 바꾸므로, 다른 기록이 같은 이미지에 FK로 거는 KEY SHARE 잠금과 부딪히지 않는다.
     */
    private static final String LOCK = "SELECT id, owner_profile_id, status, unattached_expires_at FROM media WHERE id IN (:ids) "
            + "ORDER BY id FOR NO KEY UPDATE";
    private static final String MARK_ATTACHED = "UPDATE media SET unattached_expires_at = NULL WHERE id IN (:ids) AND unattached_expires_at IS NOT NULL";

    private final NamedParameterJdbcTemplate jdbc;

    /** @return 찾은 행만. 없는 ID는 빠진다 */
    public Map<UUID, AttachCandidate> lock(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        return jdbc.query(LOCK, Map.of("ids", ids), (rs, row) -> {
            OffsetDateTime expires = rs.getObject("unattached_expires_at", OffsetDateTime.class);
            return new AttachCandidate(rs.getObject("id", UUID.class), rs.getObject("owner_profile_id", UUID.class), rs.getString("status"),
                    expires == null ? null : expires.toInstant());
        }).stream().collect(Collectors.toMap(AttachCandidate::id, Function.identity()));
    }

    /** 미첨부 정리 대상에서 뺀다. updated_at(상태 변경 시각)은 상태가 그대로라 두지 않는다. */
    public void markAttached(Collection<UUID> ids) {
        if (!ids.isEmpty()) {
            jdbc.update(MARK_ATTACHED, Map.of("ids", ids));
        }
    }
}
