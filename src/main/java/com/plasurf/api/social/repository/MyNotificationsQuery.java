package com.plasurf.api.social.repository;

import com.plasurf.api.social.entity.NotificationKind;
import com.plasurf.api.social.entity.ReceivedNotification;
import com.plasurf.api.social.entity.ReceivedNotification.Actor;
import com.plasurf.api.social.entity.ReceivedNotification.SortKey;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * 받은 알림 목록과 읽지 않은 수.
 * 근거: plasurf-docs design/api/social.md "알림 목록 조회" 처리 조건(plasurf-docs PR #12), design/data-model.md "notifications"
 * SQL로 읽는 이유: 행위자의 열람 조건(프로필, 계정, 노출 제한, 차단)과 요청 상태를 한 번에 붙여 읽는다(MyProfilesQuery와 같은 방식).
 *
 * 행위자를 "지금 볼 수 있는" 조건(ACTOR_VISIBLE): 행위자 프로필과 그 계정이 모두 ACTIVE이고, 행위자 프로필에 종료되지 않은
 * 노출 제한이 없고, 수신 프로필과 어느 방향으로도 차단하지 않았다. 하나라도 어기면 actor는 null이고 알림은 목록에 남는다.
 * 노출 제한 판정: design/data-model.md "moderation_actions"(대상 종류와 ID가 같고 ended_at이 빈 RESTRICT_VISIBILITY).
 * 주의: 내 프로필(GET /me/profile)의 관계 수도 같은 조건으로 센다(design/api/profiles.md MyProfile, PR #12). 지금은 같은 파일을 동시에
 *       만들지 않으려고 여기에 따로 두었다. 두 곳이 생기면 공통 조건 하나로 합친다.
 *
 * 읽음 시각은 바꾸지 않는다(문서). 이 클래스에는 SELECT만 있다.
 */
@Repository
@RequiredArgsConstructor
public class MyNotificationsQuery {

    private static final String ACTOR_VISIBLE = "a.status = 'ACTIVE' "
            + "AND EXISTS (SELECT 1 FROM accounts acc WHERE acc.id = a.account_id AND acc.status = 'ACTIVE') "
            + "AND NOT EXISTS (SELECT 1 FROM moderation_actions m WHERE m.target_type = 'PROFILE' AND m.target_id = a.id "
            + "AND m.action_type = 'RESTRICT_VISIBILITY' AND m.ended_at IS NULL) "
            + "AND NOT EXISTS (SELECT 1 FROM profile_blocks b "
            + "WHERE (b.blocker_profile_id = n.recipient_profile_id AND b.blocked_profile_id = a.id) "
            + "OR (b.blocker_profile_id = a.id AND b.blocked_profile_id = n.recipient_profile_id))";

    private static final String SELECT = "SELECT n.id, n.kind, n.created_at, n.read_at, "
            + "a.id AS actor_id, a.username AS actor_username, a.nickname AS actor_nickname, a.photo_media_id AS actor_photo_media_id, "
            + "fr.id AS pending_request_id "
            + "FROM notifications n "
            + "LEFT JOIN profiles a ON a.id = n.actor_profile_id AND " + ACTOR_VISIBLE + " "
            + "LEFT JOIN follow_requests fr ON fr.id = n.follow_request_id "
            + "AND fr.status = 'PENDING' AND fr.target_profile_id = n.recipient_profile_id "
            + "WHERE n.recipient_profile_id = ? ";

    /** 정렬: 생성 시각 내림차순, 같으면 id 내림차순(문서). 커서 조건도 같은 순서의 행 비교라 같은 시각의 알림이 빠지거나 겹치지 않는다. */
    private static final String ORDER = "ORDER BY n.created_at DESC, n.id DESC LIMIT ?";
    private static final String FIRST_PAGE = SELECT + ORDER;
    private static final String NEXT_PAGE = SELECT + "AND (n.created_at, n.id) < (?, ?) " + ORDER;

    private static final String COUNT_UNREAD = "SELECT count(*) FROM notifications WHERE recipient_profile_id = ? AND read_at IS NULL";

    private static final RowMapper<ReceivedNotification> ROW = MyNotificationsQuery::map;

    private final JdbcTemplate jdbc;

    /**
     * @param after 이전 페이지 마지막 알림의 정렬 키. 첫 페이지면 null
     * @param fetchSize 읽을 최대 건수(PageLimit.fetchSize)
     */
    public List<ReceivedNotification> findPage(UUID recipientProfileId, SortKey after, int fetchSize) {
        if (after == null) {
            return jdbc.query(FIRST_PAGE, ROW, recipientProfileId, fetchSize);
        }
        return jdbc.query(NEXT_PAGE, ROW, recipientProfileId, utc(after.createdAt()), after.id(), fetchSize);
    }

    /** 수신 프로필의 읽지 않은 알림 전체 수. 페이지와 행위자 열람 여부와 관계없이 센다(문서). */
    public long countUnread(UUID recipientProfileId) {
        Long count = jdbc.queryForObject(COUNT_UNREAD, Long.class, recipientProfileId);
        return count == null ? 0 : count;
    }

    private static ReceivedNotification map(ResultSet rs, int row) throws SQLException {
        UUID actorId = rs.getObject("actor_id", UUID.class);
        Actor actor = actorId == null ? null : new Actor(actorId, rs.getString("actor_username"), rs.getString("actor_nickname"),
                rs.getObject("actor_photo_media_id", UUID.class));
        return new ReceivedNotification(rs.getObject("id", UUID.class), NotificationKind.valueOf(rs.getString("kind")),
                instant(rs, "created_at"), instant(rs, "read_at"), actor, rs.getObject("pending_request_id", UUID.class));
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
