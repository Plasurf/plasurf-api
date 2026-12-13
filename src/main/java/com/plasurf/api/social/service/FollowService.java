package com.plasurf.api.social.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.social.dto.FollowResultResponse;
import com.plasurf.api.social.dto.ProfileRelationshipResponse;
import com.plasurf.api.social.entity.NotificationKind;
import com.plasurf.api.social.entity.Relationship;
import com.plasurf.api.social.repository.FollowRepository;
import com.plasurf.api.social.repository.FollowRequestRepository;
import com.plasurf.api.social.repository.NotificationRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 관계 상태 조회, 팔로우 시작과 해제.
 * 근거: plasurf-docs design/api/social.md "프로필 관계 상태 조회", "팔로우 시작 또는 요청", "팔로우 해제", "관계 상태와 요청 처리"
 *       (plasurf-docs PR #18, #19), policies/product-policy.md "팔로우와 차단 및 알림"
 *
 * 대상 확인 순서: 자기 자신(403) → 대상이 없거나 숨김(404) → 차단(403, 팔로우 시작만).
 */
@Service
@RequiredArgsConstructor
public class FollowService {

    private final MemberPrincipalResolver memberPrincipalResolver;
    private final RelationshipTargets relationshipTargets;
    private final FollowRepository followRepository;
    private final FollowRequestRepository followRequestRepository;
    private final NotificationRepository notificationRepository;
    private final Clock clock;

    /**
     * @throws ApiException 403 FORBIDDEN(자기 자신), 404 NOT_FOUND(없거나 숨김)
     */
    @Transactional(readOnly = true)
    public ProfileRelationshipResponse relationship(UUID viewerId, UUID targetId) {
        return ProfileRelationshipResponse.from(relationshipTargets.reachable(viewerId, targetId));
    }

    /**
     * 공개 대상은 팔로우를 성립시키고 대상에게 새 팔로워 알림을, 비공개 대상은 대기 요청을 만들고 대상에게 요청 알림을 만든다.
     * 이미 팔로우 중이거나 대기 요청이 있으면 같은 결과를 돌려주고 알림을 만들지 않는다.
     *
     * 두 프로필을 잠근 뒤 관계를 읽는다(data-model "profile_blocks": 팔로우 생성과 차단은 같은 순서로 잠그고 다시 확인한다).
     * 그래서 같은 두 프로필의 팔로우, 승인, 차단, 공개 설정 변경이 한 번에 하나씩 지나간다. 잠금이 없어도 중복 행은 고유 제약
     * (follows 기본키, uq_follow_requests_pending)과 ON CONFLICT가 막고 알림은 새로 만든 쪽만 만든다.
     *
     * @throws ApiException 403 FORBIDDEN(자기 자신, 어느 방향이든 차단), 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE(잠근 뒤 다시 확인),
     *         404 NOT_FOUND(없거나 숨김)
     */
    @Transactional
    public FollowResultResponse follow(MemberPrincipal member, UUID targetId) {
        UUID viewerId = member.profileId();
        Relationship.rejectSelf(viewerId, targetId);
        followRepository.lockPair(viewerId, targetId);
        // 행위자의 프로필 삭제를 기다렸을 수 있다. 다시 보지 않으면 지운 프로필의 관계를 새로 만든다.
        memberPrincipalResolver.recheck(member);
        Relationship relationship = relationshipTargets.reachable(viewerId, targetId);
        relationship.requireNotBlocked();
        if (relationship.following()) {
            return FollowResultResponse.following();
        }
        Instant now = clock.instant();
        if (!relationship.targetPrivate()) {
            if (followRepository.insert(viewerId, targetId, now)) {
                notificationRepository.add(targetId, viewerId, NotificationKind.FOLLOWER_ADDED, null, now);
            }
            return FollowResultResponse.following();
        }
        if (relationship.pendingRequestId() != null) {
            return FollowResultResponse.requested(relationship.pendingRequestId());
        }
        UUID created = followRequestRepository.insertPending(viewerId, targetId, now).orElse(null);
        if (created == null) {
            // 잠금 밖에서 같은 방향의 요청이 먼저 들어간 경우. 그 요청이 결과이고 알림은 그쪽이 만들었다.
            return FollowResultResponse.requested(followRequestRepository.findPendingId(viewerId, targetId).orElseThrow());
        }
        notificationRepository.add(targetId, viewerId, NotificationKind.FOLLOW_REQUEST_RECEIVED, created, now);
        return FollowResultResponse.requested(created);
    }

    /**
     * 같은 방향의 팔로우와 친한 친구 지정을 지운다. 없어도 성공이고, 차단 관계여도 막지 않는다(차단은 팔로우 시작과 친한 친구 지정만 막는다).
     * 대기 요청은 취소하지 않는다(요청 결정 API의 일). 알림은 만들지 않는다.
     *
     * @throws ApiException 403 FORBIDDEN(자기 자신), 404 NOT_FOUND(없거나 숨김)
     */
    @Transactional
    public void unfollow(UUID viewerId, UUID targetId) {
        relationshipTargets.reachable(viewerId, targetId);
        followRepository.delete(viewerId, targetId);
    }
}
