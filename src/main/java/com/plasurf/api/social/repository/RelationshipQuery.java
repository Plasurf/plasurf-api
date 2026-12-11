package com.plasurf.api.social.repository;

import com.plasurf.api.profile.repository.VisibleProfileSql;
import com.plasurf.api.social.entity.Relationship;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 현재 프로필에서 대상 프로필을 향하는 관계와 대상 상태를 한 번에 읽는다.
 * 근거: plasurf-docs design/api/social.md "관계 상태와 요청 처리", "대상 확인과 반복 요청", design/data-model.md follows, follow_requests,
 *       profile_blocks
 *
 * 숨김 판정은 VisibleProfileSql.available을 쓴다. visibleTo가 아닌 이유: 차단 관계의 대상은 404가 아니라 관계 상태(blocked)나
 * 403으로 답해야 해서 차단을 따로 읽는다.
 */
@Repository
@RequiredArgsConstructor
public class RelationshipQuery {

    private static final String FIND = "SELECT p.visibility = 'PRIVATE' AS target_private, "
            + VisibleProfileSql.available("p.id") + " AS available, "
            + "EXISTS (SELECT 1 FROM profile_blocks b WHERE b.blocker_profile_id = :viewer AND b.blocked_profile_id = p.id) AS blocked_by_viewer, "
            + "EXISTS (SELECT 1 FROM profile_blocks b WHERE b.blocker_profile_id = p.id AND b.blocked_profile_id = :viewer) AS blocking_viewer, "
            + "f.follower_profile_id IS NOT NULL AS following, f.close_friend_at IS NOT NULL AS close_friend, r.id AS pending_request_id "
            + "FROM profiles p "
            + "LEFT JOIN follows f ON f.follower_profile_id = :viewer AND f.followed_profile_id = p.id "
            // 같은 방향의 PENDING은 uq_follow_requests_pending으로 많아야 하나라 행이 늘지 않는다.
            + "LEFT JOIN follow_requests r ON r.requester_profile_id = :viewer AND r.target_profile_id = p.id AND r.status = 'PENDING' "
            + "WHERE p.id = :target";

    private final NamedParameterJdbcTemplate jdbc;

    /** @return 대상 프로필 행이 없으면 빈 값 */
    public Optional<Relationship> find(UUID viewerId, UUID targetId) {
        return jdbc.query(FIND, Map.of("viewer", viewerId, "target", targetId), (rs, row) -> new Relationship(
                        rs.getBoolean("available"), rs.getBoolean("target_private"), rs.getBoolean("blocked_by_viewer"),
                        rs.getBoolean("blocking_viewer"), rs.getBoolean("following"), rs.getBoolean("close_friend"),
                        rs.getObject("pending_request_id", UUID.class)))
                .stream()
                .findFirst();
    }
}
