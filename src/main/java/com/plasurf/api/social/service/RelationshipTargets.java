package com.plasurf.api.social.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.social.entity.Relationship;
import com.plasurf.api.social.repository.RelationshipQuery;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 관계 API(팔로우, 친한 친구, 차단)가 같이 쓰는 대상 확인.
 * 근거: plasurf-docs design/api/social.md "대상 확인과 반복 요청"(plasurf-docs PR #18, #21)
 */
@Component
@RequiredArgsConstructor
public class RelationshipTargets {

    private final RelationshipQuery relationshipQuery;

    /**
     * 자기 자신이면 403, 대상이 없거나 숨김(삭제, 계정 비활성, 노출 제한)이면 404. 차단은 여기서 보지 않는다(API마다 다르다).
     * 잠금이 필요한 쓰기는 FollowRepository.lockPair를 먼저 부른 뒤 이것을 부른다.
     *
     * @throws ApiException 403 FORBIDDEN, 404 NOT_FOUND
     */
    public Relationship reachable(UUID viewerId, UUID targetId) {
        Relationship.rejectSelf(viewerId, targetId);
        Relationship relationship = relationshipQuery.find(viewerId, targetId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        relationship.requireAvailable();
        return relationship;
    }
}
