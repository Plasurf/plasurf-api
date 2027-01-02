package com.plasurf.api.social.repository;

import com.plasurf.api.social.entity.NotificationKind;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 알림 생성과 읽음 기록. 목록 조회는 MyNotificationsQuery다.
 * 근거: plasurf-docs design/data-model.md "notifications", design/api/social.md "알림 생성", "알림 읽음 처리"
 */
@Repository
@RequiredArgsConstructor
public class NotificationRepository {

    /** id는 PostgreSQL 18의 uuidv7()로 만든다(FollowRequestRepository와 같은 이유). */
    private static final String INSERT = "INSERT INTO notifications (id, recipient_profile_id, actor_profile_id, kind, follow_request_id, created_at) "
            + "VALUES (uuidv7(), ?, ?, ?, ?, ?)";

    /** 최초 읽음 시각만 기록한다: 이미 읽었으면 그대로 둔다. 남이 받은 알림은 0건이다. */
    private static final String MARK_READ = "UPDATE notifications SET read_at = COALESCE(read_at, ?) WHERE id = ? AND recipient_profile_id = ?";

    /** 서로 관계가 있는 두 프로필을 동시에 지우면 같은 행들을 지운다. 정해진 순서로 먼저 잠가 교착되지 않게 한다. */
    private static final String DELETE_ALL_OF = "WITH l AS (SELECT id FROM notifications "
            + "WHERE recipient_profile_id = ? OR actor_profile_id = ? ORDER BY id FOR UPDATE) "
            + "DELETE FROM notifications t USING l WHERE t.id = l.id";

    private final JdbcTemplate jdbc;

    /**
     * @param actorId 행동한 프로필
     * @param followRequestId 관련 요청. 새 팔로워 알림이면 null
     */
    public void add(UUID recipientId, UUID actorId, NotificationKind kind, UUID followRequestId, Instant now) {
        jdbc.update(INSERT, recipientId, actorId, kind.name(), followRequestId, now.atOffset(ZoneOffset.UTC));
    }

    /** @return 수신 프로필의 알림이면 true(이미 읽었어도 true). 없거나 남의 알림이면 false */
    public boolean markRead(UUID notificationId, UUID recipientId, Instant now) {
        return jdbc.update(MARK_READ, now.atOffset(ZoneOffset.UTC), notificationId, recipientId) == 1;
    }

    /** 프로필 삭제. 받은 알림과 이 프로필이 만든 알림을 모두 지운다. */
    public void deleteAllOf(UUID profileId) {
        jdbc.update(DELETE_ALL_OF, profileId, profileId);
    }
}
