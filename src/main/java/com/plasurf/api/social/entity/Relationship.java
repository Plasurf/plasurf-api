package com.plasurf.api.social.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.UUID;

/**
 * 현재 프로필(viewer)에서 대상 프로필을 향하는 관계와, 관계 API가 대상을 다룰 수 있는지에 필요한 대상 상태.
 * 근거: plasurf-docs design/api/social.md "관계 상태와 요청 처리", "대상 확인과 반복 요청"(plasurf-docs PR #18)
 *
 * @param available 대상 프로필과 계정이 활성이고 노출 제한이 없다(VisibleProfileSql.available). 차단은 따로 본다
 * @param targetPrivate 대상 프로필이 비공개다
 * @param blockedByViewer viewer가 대상을 차단했다
 * @param blockingViewer 대상이 viewer를 차단했다
 * @param following viewer가 대상을 팔로우하고 있다(follows 행)
 * @param closeFriend viewer가 대상을 친한 친구로 지정했다(follows.close_friend_at)
 * @param pendingRequestId viewer가 대상에게 보낸 대기 요청. 없으면 null
 */
public record Relationship(boolean available, boolean targetPrivate, boolean blockedByViewer, boolean blockingViewer,
        boolean following, boolean closeFriend, UUID pendingRequestId) {

    /**
     * 자기 자신은 관계 상태 조회를 포함해 403이다. 대상 상태를 읽기 전에 본다(자기 자신은 늘 있으므로 404와 겹치지 않는다).
     *
     * @throws ApiException 403 FORBIDDEN
     */
    public static void rejectSelf(UUID viewerId, UUID targetId) {
        if (viewerId.equals(targetId)) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
    }

    /**
     * 대상이 삭제됐거나 계정이 활성이 아니거나 노출 제한이 있으면 404다. 대상이 없을 때는 부르는 쪽이 404를 낸다.
     *
     * @throws ApiException 404 NOT_FOUND
     */
    public void requireAvailable() {
        if (!available) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
    }

    /**
     * 어느 방향이든 차단이 있으면 팔로우를 시작할 수 없다. 누가 차단했는지에 따라 응답을 나누지 않는다.
     *
     * @throws ApiException 403 FORBIDDEN
     */
    public void requireNotBlocked() {
        if (blockedByViewer || blockingViewer) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
    }

    /**
     * 차단 관계면 none이다. 차단하면 양방향 관계와 대기 요청을 정리하므로 보통은 행이 없지만, 대상만 viewer를 차단한 경우도
     * none이라고 문서가 정해 두어 행과 관계없이 지킨다.
     */
    public FollowState followState() {
        if (blockedByViewer || blockingViewer) {
            return FollowState.NONE;
        }
        if (following) {
            return FollowState.FOLLOWING;
        }
        return pendingRequestId == null ? FollowState.NONE : FollowState.REQUESTED;
    }

    /** 대기 중인 본인 요청. 팔로우 중이거나 차단 관계면 null이다(followState가 requested일 때만 값이 있다). */
    public UUID requestId() {
        return followState() == FollowState.REQUESTED ? pendingRequestId : null;
    }

    /** 친한 친구 지정은 팔로우 중일 때만 있다. */
    public boolean closeFriendShown() {
        return followState() == FollowState.FOLLOWING && closeFriend;
    }

    /** viewer가 대상을 차단했을 때만 참. 대상만 viewer를 차단했으면 거짓이다(누가 먼저 차단했는지 드러내지 않는다). */
    public boolean blocked() {
        return blockedByViewer;
    }
}
