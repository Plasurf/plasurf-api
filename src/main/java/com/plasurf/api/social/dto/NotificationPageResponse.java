package com.plasurf.api.social.dto;

import com.plasurf.api.common.page.CursorPage;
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
     * @param readAt 아직 읽지 않았으면 null
     * @param actor 행위자를 지금 볼 수 없으면 null
     * @param followRequestId 처리 권한이 있는 대기 요청일 때만 있다(ReceivedNotification.followRequestIdForActions)
     */
    public record Item(UUID id, NotificationKind kind, Instant createdAt, Instant readAt, ProfileRef actor, UUID followRequestId) {

        static Item from(ReceivedNotification notification) {
            ReceivedNotification.Actor actor = notification.actor();
            return new Item(notification.id(), notification.kind(), notification.createdAt(), notification.readAt(),
                    actor == null ? null : ProfileRef.from(actor), notification.followRequestIdForActions());
        }
    }

    /**
     * ProfileRef. 주의: 같은 모양이 auth.dto.MyProfilesResponse(Item, Photo)에도 있다. 공용 ProfileRef가 생기면 그쪽으로 합친다.
     *
     * @param nickname 없으면 null
     * @param photo 사진이 없으면 null
     */
    public record ProfileRef(UUID id, String username, String nickname, Photo photo) {

        static ProfileRef from(ReceivedNotification.Actor actor) {
            return new ProfileRef(actor.id(), actor.username(), actor.nickname(),
                    actor.photoMediaId() == null ? null : Photo.ofProfile(actor.id(), actor.photoMediaId()));
        }
    }

    /**
     * 회원 첨부 MediaRef. accessPath는 회원 API 기본 주소(/api/v1) 뒤에 붙는 경로다(design/api/places-and-records.md MediaRef).
     * 경로 모양은 MyProfilesResponse.Photo.ofProfile과 같다.
     */
    public record Photo(UUID id, String accessPath) {

        static Photo ofProfile(UUID profileId, UUID mediaId) {
            return new Photo(mediaId, "/profiles/" + profileId + "/photo/" + mediaId);
        }
    }
}
