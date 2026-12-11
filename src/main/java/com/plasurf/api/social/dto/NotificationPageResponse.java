package com.plasurf.api.social.dto;

import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.profile.dto.ProfileRef;
import com.plasurf.api.social.entity.NotificationKind;
import com.plasurf.api.social.entity.ReceivedNotification;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 근거: plasurf-docs design/api/openapi/member/social.yaml listNotifications, NotificationPage, Notification,
 *       components.yaml ProfileRef, MediaRef
 *
 * @param nextCursor 다음 페이지가 없으면 null
 * @param unreadCount 수신 프로필의 읽지 않은 알림 전체 수(현재 페이지와 actor가 null인 알림 여부와 관계없음)
 */
public record NotificationPageResponse(List<Item> items, String nextCursor, long unreadCount) {

    public static NotificationPageResponse of(CursorPage<ReceivedNotification> page, long unreadCount) {
        CursorPage<Item> items = page.map(Item::from);
        return new NotificationPageResponse(items.items(), items.nextCursor(), unreadCount);
    }

    /**
     * 알림 하나(Notification). 알림 읽음 처리의 응답도 같은 모양이다(social.md "알림 읽음 처리").
     *
     * @param readAt 아직 읽지 않았으면 null
     * @param actor 행위자를 지금 볼 수 없으면 null
     * @param followRequestId 처리 권한이 있는 대기 요청일 때만 있다(ReceivedNotification.followRequestIdForActions)
     */
    public record Item(UUID id, NotificationKind kind, Instant createdAt, Instant readAt, ProfileRef actor, UUID followRequestId) {

        public static Item from(ReceivedNotification notification) {
            ReceivedNotification.Actor actor = notification.actor();
            return new Item(notification.id(), notification.kind(), notification.createdAt(), notification.readAt(),
                    actor == null ? null : ProfileRef.of(actor.id(), actor.username(), actor.nickname(), actor.photoMediaId()),
                    notification.followRequestIdForActions());
        }
    }
}
