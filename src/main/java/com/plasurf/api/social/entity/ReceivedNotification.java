package com.plasurf.api.social.entity;

import com.plasurf.api.common.page.CursorKeys;
import java.time.Instant;
import java.util.UUID;

/**
 * 수신 프로필이 받은 알림 하나와, 지금 보여 줄 수 있는 관련 정보.
 * 근거: plasurf-docs design/api/social.md "알림 목록 조회" 처리 조건(plasurf-docs PR #12), "알림 형식과 신고 처리"
 *
 * @param readAt 아직 읽지 않았으면 null
 * @param actor 행위자를 지금 볼 수 있을 때만 있다. 볼 수 있는지는 조회 쿼리가 판단한다(MyNotificationsQuery)
 * @param pendingFollowRequestId 관련 요청이 아직 대기 중이고 수신 프로필이 그 요청의 대상일 때만 있다
 */
public record ReceivedNotification(UUID id, NotificationKind kind, Instant createdAt, Instant readAt,
        Actor actor, UUID pendingFollowRequestId) {

    /**
     * 웹이 승인과 거절 동작을 표시할 요청 ID. 그 밖에는 null이다.
     * 받은 팔로우 요청 알림이고, 요청이 대기 중이며 수신 프로필이 대상이고, 행위자를 볼 수 있을 때만 준다(문서).
     */
    public UUID followRequestIdForActions() {
        if (kind != NotificationKind.FOLLOW_REQUEST_RECEIVED || actor == null) {
            return null;
        }
        return pendingFollowRequestId;
    }

    /** 목록 정렬 키(생성 시각 내림차순, 같으면 id 내림차순). 다음 페이지 커서에 담는다. */
    public SortKey sortKey() {
        return new SortKey(createdAt, id);
    }

    /** @param nickname 없으면 null @param photoMediaId 사진이 없으면 null */
    public record Actor(UUID id, String username, String nickname, UUID photoMediaId) {
    }

    /**
     * 커서에 담는 정렬 키. 이 키보다 뒤(더 오래됐거나, 같은 시각이면 id가 작은) 알림이 다음 페이지다.
     * 커서에서 읽을 때 DB에 넘길 수 없는 시각은 생성자가 거절한다(400 INVALID_CURSOR, CursorKeys).
     */
    public record SortKey(Instant createdAt, UUID id) {

        public SortKey {
            CursorKeys.requireStorable(createdAt);
        }
    }
}
