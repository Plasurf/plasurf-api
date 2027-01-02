package com.plasurf.api.social.dto;

import com.plasurf.api.social.entity.FollowState;
import com.plasurf.api.social.entity.Relationship;
import java.util.UUID;

/**
 * 근거: plasurf-docs design/api/openapi/member/social.yaml getProfileRelationship, ProfileRelationship
 *
 * @param requestId 현재 프로필이 보낸 대기 요청이 없으면 null
 * @param blocked 현재 프로필이 대상을 차단했을 때만 true
 */
public record ProfileRelationshipResponse(FollowState follow, UUID requestId, boolean closeFriend, boolean blocked) {

    public static ProfileRelationshipResponse from(Relationship relationship) {
        return new ProfileRelationshipResponse(relationship.followState(), relationship.requestId(), relationship.closeFriendShown(),
                relationship.blocked());
    }
}
