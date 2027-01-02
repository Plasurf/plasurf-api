package com.plasurf.api.social.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.time.Instant;
import java.util.UUID;

/**
 * 팔로우 요청 한 건(follow_requests 행).
 * 근거: plasurf-docs design/data-model.md "follow_requests", design/api/social.md "관계 상태와 요청 처리"
 */
public record FollowRequest(UUID id, UUID requesterId, UUID targetId, FollowRequestStatus status, Instant createdAt) {

    /**
     * 승인과 거절은 수신자, 취소는 발신자만 한다. 요청의 당사자가 아니거나 다른 쪽의 결정이면 403이다.
     *
     * @throws ApiException 403 FORBIDDEN
     */
    public void authorize(UUID profileId, FollowDecision decision) {
        UUID decider = decision.decider() == FollowDecision.Party.TARGET ? targetId : requesterId;
        if (!decider.equals(profileId)) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
    }

    /** profileId가 아닌 쪽. authorize를 통과한 당사자에게만 쓴다. */
    public UUID counterpartOf(UUID profileId) {
        return requesterId.equals(profileId) ? targetId : requesterId;
    }

    /**
     * 결정을 반영하지 못했을 때(이미 대기가 끝났을 때) 지금 상태로 답할 수 있는지. 같은 결정이 이미 반영돼 있으면 같은 결과를 돌려주고
     * (social.md "이미 반영된 상태를 다시 요청하면 같은 결과를 반환한다"), 다른 결정이 먼저 끝났으면 409다.
     *
     * @throws ApiException 409 FOLLOW_REQUEST_RESOLVED
     */
    public void requireResolvedAs(FollowDecision decision) {
        if (status != decision.result()) {
            throw new ApiException(ErrorCode.FOLLOW_REQUEST_RESOLVED);
        }
    }
}
