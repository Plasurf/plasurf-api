package com.plasurf.api.social.dto;

import com.plasurf.api.social.entity.FollowState;
import java.util.UUID;

/**
 * 근거: plasurf-docs design/api/openapi/member/social.yaml followProfile, FollowResult
 *
 * @param follow following 또는 requested
 * @param requestId 대기 중인 요청 ID. 성립한 팔로우면 null
 */
public record FollowResultResponse(FollowState follow, UUID requestId) {

    public static FollowResultResponse following() {
        return new FollowResultResponse(FollowState.FOLLOWING, null);
    }

    public static FollowResultResponse requested(UUID requestId) {
        return new FollowResultResponse(FollowState.REQUESTED, requestId);
    }
}
