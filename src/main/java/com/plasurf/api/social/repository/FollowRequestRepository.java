package com.plasurf.api.social.repository;

import com.plasurf.api.profile.repository.VisibleProfileSql;
import com.plasurf.api.social.entity.FollowRequest;
import com.plasurf.api.social.entity.FollowRequestDirection;
import com.plasurf.api.social.entity.FollowRequestEntry;
import com.plasurf.api.social.entity.FollowRequestEntry.Party;
import com.plasurf.api.social.entity.FollowRequestEntry.SortKey;
import com.plasurf.api.social.entity.FollowRequestStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 팔로우 요청(follow_requests)의 등록, 결정, 조회.
 * 근거: plasurf-docs design/data-model.md "follow_requests", design/api/social.md "관계 상태와 요청 처리", "목록"(plasurf-docs PR #18)
 */
@Repository
@RequiredArgsConstructor
public class FollowRequestRepository {

    private static final String FIND = "SELECT id, requester_profile_id, target_profile_id, status, created_at FROM follow_requests WHERE id = :id";

    /**
     * 같은 방향의 PENDING은 부분 고유 인덱스 uq_follow_requests_pending으로 하나뿐이다. 겹치면 넣지 않고 빈 결과를 돌려준다.
     * id는 PostgreSQL 18의 uuidv7()로 만든다(앞부분이 시각이라 새 행이 인덱스 끝에 붙는다. 엔티티의 UUIDv7과 같은 이유).
     */
    private static final String INSERT_PENDING = "INSERT INTO follow_requests (id, requester_profile_id, target_profile_id, status, created_at) "
            + "VALUES (uuidv7(), :requester, :target, 'PENDING', :now) "
            + "ON CONFLICT (requester_profile_id, target_profile_id) WHERE status = 'PENDING' DO NOTHING RETURNING id";
    private static final String FIND_PENDING = "SELECT id FROM follow_requests "
            + "WHERE requester_profile_id = :requester AND target_profile_id = :target AND status = 'PENDING'";

    /** 먼저 끝난 결정만 남긴다: PENDING일 때만 바꾼다. 동시에 온 다른 결정은 행 잠금을 기다린 뒤 조건을 다시 보고 0건이 된다. */
    private static final String RESOLVE = "UPDATE follow_requests SET status = :status, resolved_at = :now WHERE id = :id AND status = 'PENDING'";

    /** 두 방향의 대기 요청을 끝낸다(차단). 끝난 요청은 건드리지 않는다(social.md "대상 확인과 반복 요청", plasurf-docs PR #19). */
    private static final String CANCEL_BETWEEN = "UPDATE follow_requests SET status = 'CANCELED', resolved_at = :now WHERE status = 'PENDING' "
            + "AND ((requester_profile_id = :first AND target_profile_id = :second) OR (requester_profile_id = :second AND target_profile_id = :first))";

    /**
     * 받은 대기 요청을 모두 승인하고, 요청마다 팔로우와 요청자의 승인 알림을 만든다. 요청 행은 ID 순서로 잠근다(data-model media의 프로필 수정).
     * 한 문장으로 쓴 이유: 대기 요청이 많아도 왕복이 한 번이고, 승인한 바로 그 행에서만 팔로우와 알림이 나온다.
     * 차단 조건은 방어용이다. 차단하면 같은 프로필 잠금 아래에서 대기 요청을 끝내므로 겹치지 않지만, 승인은 잠근 뒤 다시 확인한다(data-model
     * "follow_requests"). 요청자의 탈퇴 예약과 노출 제한은 보지 않는다(design/api/profiles.md "내 프로필 수정").
     */
    private static final String APPROVE_ALL = "WITH pending AS (SELECT r.id FROM follow_requests r WHERE r.target_profile_id = :target "
            + "AND r.status = 'PENDING' AND NOT EXISTS (SELECT 1 FROM profile_blocks b "
            + "WHERE (b.blocker_profile_id = r.target_profile_id AND b.blocked_profile_id = r.requester_profile_id) "
            + "OR (b.blocker_profile_id = r.requester_profile_id AND b.blocked_profile_id = r.target_profile_id)) "
            + "ORDER BY r.id FOR NO KEY UPDATE OF r), "
            + "approved AS (UPDATE follow_requests r SET status = 'APPROVED', resolved_at = :now FROM pending WHERE r.id = pending.id "
            + "RETURNING r.id, r.requester_profile_id, r.target_profile_id), "
            + "followed AS (INSERT INTO follows (follower_profile_id, followed_profile_id, created_at) "
            + "SELECT requester_profile_id, target_profile_id, :now FROM approved ON CONFLICT (follower_profile_id, followed_profile_id) DO NOTHING) "
            + "INSERT INTO notifications (id, recipient_profile_id, actor_profile_id, kind, follow_request_id, created_at) "
            + "SELECT uuidv7(), requester_profile_id, target_profile_id, 'FOLLOW_REQUEST_APPROVED', id, :now FROM approved";
    private static final String SELECT_ENTRY = "SELECT r.id, r.status, r.created_at, "
            + "f.id AS from_id, f.username AS from_username, f.nickname AS from_nickname, f.photo_media_id AS from_photo_media_id, "
            + "t.id AS to_id, t.username AS to_username, t.nickname AS to_nickname, t.photo_media_id AS to_photo_media_id "
            + "FROM follow_requests r "
            + "JOIN profiles f ON f.id = r.requester_profile_id "
            + "JOIN profiles t ON t.id = r.target_profile_id ";
    private static final String FIND_ENTRY = SELECT_ENTRY + "WHERE r.id = :id";

    /**
     * 대기 중인 요청만, 상대(받은 요청은 요청자, 보낸 요청은 대상)를 지금 볼 수 있을 때만 보여 준다(social.md "목록").
     * 볼 수 있는 조건은 알림의 행위자, 관계 수와 같은 VisibleProfileSql.visibleTo다.
     */
    private static final String RECEIVED = SELECT_ENTRY + "WHERE r.status = 'PENDING' AND r.target_profile_id = :viewer "
            + "AND " + VisibleProfileSql.visibleTo(":viewer", "r.requester_profile_id") + " ";
    private static final String SENT = SELECT_ENTRY + "WHERE r.status = 'PENDING' AND r.requester_profile_id = :viewer "
            + "AND " + VisibleProfileSql.visibleTo(":viewer", "r.target_profile_id") + " ";

    /** 정렬: 접수 시각 내림차순, 같으면 요청 ID 내림차순(문서). 커서 조건도 같은 순서의 행 비교라 같은 시각의 요청이 빠지거나 겹치지 않는다. */
    private static final String AFTER = "AND (r.created_at, r.id) < (:afterCreatedAt, :afterId) ";
    private static final String ORDER = "ORDER BY r.created_at DESC, r.id DESC LIMIT :limit";

    private static final RowMapper<FollowRequestEntry> ENTRY = FollowRequestRepository::mapEntry;
    /** 지울 행이라 FOR UPDATE다. 순서는 APPROVE_ALL과 같은 ID 오름차순이다. */
    private static final String LOCK_ALL_OF = "SELECT id FROM follow_requests WHERE requester_profile_id = :profile OR target_profile_id = :profile "
            + "ORDER BY id FOR UPDATE";
    private static final String DELETE_ALL_OF = "DELETE FROM follow_requests WHERE requester_profile_id = :profile OR target_profile_id = :profile";

    private final NamedParameterJdbcTemplate jdbc;

    public Optional<FollowRequest> find(UUID id) {
        return jdbc.query(FIND, Map.of("id", id), (rs, row) -> new FollowRequest(rs.getObject("id", UUID.class),
                        rs.getObject("requester_profile_id", UUID.class), rs.getObject("target_profile_id", UUID.class),
                        FollowRequestStatus.valueOf(rs.getString("status")), instant(rs, "created_at")))
                .stream()
                .findFirst();
    }

    /** @return 새로 만든 요청 ID. 같은 방향의 대기 요청이 이미 있어 만들지 않았으면 빈 값 */
    public Optional<UUID> insertPending(UUID requesterId, UUID targetId, Instant now) {
        return jdbc.query(INSERT_PENDING, Map.of("requester", requesterId, "target", targetId, "now", utc(now)),
                        (rs, row) -> rs.getObject("id", UUID.class))
                .stream()
                .findFirst();
    }

    public Optional<UUID> findPendingId(UUID requesterId, UUID targetId) {
        return jdbc.query(FIND_PENDING, Map.of("requester", requesterId, "target", targetId), (rs, row) -> rs.getObject("id", UUID.class))
                .stream()
                .findFirst();
    }

    /**
     * 대기 중인 요청을 끝낸다.
     *
     * @return 반영했으면 true. 이미 대기가 끝났으면(다른 결정이 먼저 끝났으면) false
     */
    public boolean resolve(UUID id, FollowRequestStatus status, Instant now) {
        return jdbc.update(RESOLVE, Map.of("id", id, "status", status.name(), "now", utc(now))) == 1;
    }

    /** 두 프로필 사이의 대기 요청을 방향과 관계없이 CANCELED와 끝난 시각으로 바꾼다. */
    public void cancelPendingBetween(UUID first, UUID second, Instant now) {
        jdbc.update(CANCEL_BETWEEN, Map.of("first", first, "second", second, "now", utc(now)));
    }

    /** 전제조건: 받는 프로필 행을 잠갔다. 잠그지 않으면 승인하는 사이 새 대기 요청이 들어와 공개 프로필에 남는다. */
    public void approveAllPending(UUID targetId, Instant now) {
        jdbc.update(APPROVE_ALL, Map.of("target", targetId, "now", utc(now)));
    }

    /** 보내거나 받은 요청을 끝난 것까지 모두 잠근다. 전제조건: 프로필 행을 잠가 새 요청이 생기지 않는다. */
    public void lockAllOf(UUID profileId) {
        jdbc.queryForList(LOCK_ALL_OF, Map.of("profile", profileId), UUID.class);
    }

    /** 전제조건: lockAllOf로 잠갔고, 이 요청을 가리키는 알림을 먼저 지웠다(외래 키). */
    public void deleteAllOf(UUID profileId) {
        jdbc.update(DELETE_ALL_OF, Map.of("profile", profileId));
    }

    public FollowRequestEntry findEntry(UUID id) {
        return jdbc.queryForObject(FIND_ENTRY, Map.of("id", id), ENTRY);
    }

    /**
     * @param after 이전 페이지 마지막 요청의 정렬 키. 첫 페이지면 null
     * @param fetchSize 읽을 최대 건수(PageLimit.fetchSize)
     */
    public List<FollowRequestEntry> findPage(UUID viewerId, FollowRequestDirection direction, SortKey after, int fetchSize) {
        Map<String, Object> params = new HashMap<>();
        params.put("viewer", viewerId);
        params.put("limit", fetchSize);
        StringBuilder sql = new StringBuilder(direction == FollowRequestDirection.RECEIVED ? RECEIVED : SENT);
        if (after != null) {
            sql.append(AFTER);
            params.put("afterCreatedAt", utc(after.createdAt()));
            params.put("afterId", after.id());
        }
        return jdbc.query(sql.append(ORDER).toString(), params, ENTRY);
    }

    private static FollowRequestEntry mapEntry(ResultSet rs, int row) throws SQLException {
        return new FollowRequestEntry(rs.getObject("id", UUID.class), party(rs, "from_"), party(rs, "to_"),
                FollowRequestStatus.valueOf(rs.getString("status")), instant(rs, "created_at"));
    }

    private static Party party(ResultSet rs, String prefix) throws SQLException {
        return new Party(rs.getObject(prefix + "id", UUID.class), rs.getString(prefix + "username"), rs.getString(prefix + "nickname"),
                rs.getObject(prefix + "photo_media_id", UUID.class));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /** PostgreSQL 드라이버가 Instant를 받지 않아 OffsetDateTime(UTC)으로 넘긴다(LoginThrottleRepository와 같다). */
    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
