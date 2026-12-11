package com.plasurf.api.social.repository;

import com.plasurf.api.social.entity.NotificationKind;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 알림 생성. 목록 조회는 MyNotificationsQuery다.
 * 근거: plasurf-docs design/data-model.md "notifications", design/api/social.md "알림 생성"
 */
@Repository
@RequiredArgsConstructor
public class NotificationRepository {

    /** id는 PostgreSQL 18의 uuidv7()로 만든다(FollowRequestRepository와 같은 이유). */
    private static final String INSERT = "INSERT INTO notifications (id, recipient_profile_id, actor_profile_id, kind, follow_request_id, created_at) "
            + "VALUES (uuidv7(), ?, ?, ?, ?, ?)";

    private final JdbcTemplate jdbc;

    /**
     * @param actorId 행동한 프로필
     * @param followRequestId 관련 요청. 새 팔로워 알림이면 null
     */
    public void add(UUID recipientId, UUID actorId, NotificationKind kind, UUID followRequestId, Instant now) {
        jdbc.update(INSERT, recipientId, actorId, kind.name(), followRequestId, now.atOffset(ZoneOffset.UTC));
    }
}
