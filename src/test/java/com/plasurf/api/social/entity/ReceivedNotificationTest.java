package com.plasurf.api.social.entity;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.social.entity.ReceivedNotification.Actor;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기준: plasurf-docs design/api/social.md "알림 목록 조회" 처리 조건(PR #12)
 * (followRequestId는 followRequestReceived이고 요청이 대기 중이며 수신 프로필이 대상이고 actor를 채울 때만)
 * 대기 중이고 내가 대상인지는 조회 쿼리가 pendingFollowRequestId로 넘긴다. 여기서는 종류와 행위자 조건을 본다.
 */
@DisplayName("받은 알림의 처리할 요청 ID")
class ReceivedNotificationTest {

    private static final Instant NOW = Instant.parse("2026-12-11T03:00:00Z");
    private static final Actor ACTOR = new Actor(UUID.randomUUID(), "actor", null, null);
    private static final UUID REQUEST = UUID.randomUUID();

    @Test
    @DisplayName("받은 요청 알림이고 대기 요청과 볼 수 있는 행위자가 있으면 요청 ID다")
    void givesPendingRequest() {
        assertThat(notification(NotificationKind.FOLLOW_REQUEST_RECEIVED, ACTOR, REQUEST).followRequestIdForActions()).isEqualTo(REQUEST);
    }

    @Test
    @DisplayName("행위자를 볼 수 없으면 null이다")
    void nullWithoutActor() {
        assertThat(notification(NotificationKind.FOLLOW_REQUEST_RECEIVED, null, REQUEST).followRequestIdForActions()).isNull();
    }

    @Test
    @DisplayName("대기 요청이 없으면 null이다")
    void nullWithoutPendingRequest() {
        assertThat(notification(NotificationKind.FOLLOW_REQUEST_RECEIVED, ACTOR, null).followRequestIdForActions()).isNull();
    }

    @Test
    @DisplayName("받은 요청 알림이 아니면 대기 요청이 있어도 null이다")
    void nullForOtherKinds() {
        assertThat(notification(NotificationKind.FOLLOW_REQUEST_APPROVED, ACTOR, REQUEST).followRequestIdForActions()).isNull();
        assertThat(notification(NotificationKind.FOLLOWER_ADDED, ACTOR, REQUEST).followRequestIdForActions()).isNull();
    }

    private static ReceivedNotification notification(NotificationKind kind, Actor actor, UUID pendingRequest) {
        return new ReceivedNotification(UUID.randomUUID(), kind, NOW, null, actor, pendingRequest);
    }
}
