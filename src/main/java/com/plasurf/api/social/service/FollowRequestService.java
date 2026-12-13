package com.plasurf.api.social.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.profile.service.PendingFollowRequests;
import com.plasurf.api.social.dto.FollowRequestPageResponse;
import com.plasurf.api.social.dto.FollowRequestResponse;
import com.plasurf.api.social.entity.FollowDecision;
import com.plasurf.api.social.entity.FollowRequest;
import com.plasurf.api.social.entity.FollowRequestDirection;
import com.plasurf.api.social.entity.FollowRequestEntry;
import com.plasurf.api.social.entity.FollowRequestEntry.SortKey;
import com.plasurf.api.social.entity.NotificationKind;
import com.plasurf.api.social.entity.Relationship;
import com.plasurf.api.social.repository.FollowRepository;
import com.plasurf.api.social.repository.FollowRequestRepository;
import com.plasurf.api.social.repository.NotificationRepository;
import com.plasurf.api.social.repository.RelationshipQuery;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 팔로우 요청 목록과 결정(승인, 거절, 취소).
 * 근거: plasurf-docs design/api/social.md "팔로우 요청 목록 조회", "팔로우 요청 승인·거절·취소", "관계 상태와 요청 처리"(plasurf-docs PR #18),
 *       design/data-model.md "follow_requests", policies/product-policy.md "팔로우와 요청 처리"
 */
@Service
@RequiredArgsConstructor
public class FollowRequestService implements PendingFollowRequests {

    /** 커서의 경로 구분값. 조회 조건은 direction이다. */
    static final String ROUTE = "GET /me/follow-requests";

    private final FollowRequestRepository followRequestRepository;
    private final FollowRepository followRepository;
    private final RelationshipQuery relationshipQuery;
    private final NotificationRepository notificationRepository;
    private final CursorCodec cursorCodec;
    private final Clock clock;

    /**
     * @param cursor 쿼리의 cursor 원문. 없으면 null
     * @throws ApiException 400 INVALID_CURSOR
     */
    @Transactional(readOnly = true)
    public FollowRequestPageResponse list(UUID viewerId, FollowRequestDirection direction, String cursor, PageLimit limit) {
        CursorScope scope = new CursorScope(ROUTE, Map.of("direction", direction.apiValue()), viewerId);
        SortKey after = cursorCodec.decode(cursor, scope, SortKey.class).orElse(null);
        CursorPage<FollowRequestEntry> page = CursorPage.of(followRequestRepository.findPage(viewerId, direction, after, limit.fetchSize()),
                limit, last -> cursorCodec.encode(scope, last.sortKey()));
        return FollowRequestPageResponse.of(page);
    }

    /**
     * 확인 순서: 요청이 없으면 404 → 결정할 수 없는 사람이면 403(당사자가 아니거나 다른 쪽의 결정) → 상대가 숨김이면 404 →
     * 대기가 끝났으면 같은 결정이면 같은 결과, 다른 결정이면 409.
     *
     * 먼저 끝난 결정만 남긴다: 요청 행을 PENDING일 때만 바꾸고(FollowRequestRepository.resolve), 동시에 온 다른 결정은 행 잠금을
     * 기다린 뒤 0건이 되어 409다. 세 결정 모두 팔로우 시작, 차단과 같은 순서로 두 프로필을 먼저 잠근 뒤 상대를 확인한다
     * (data-model "follow_requests", "profile_blocks"). 그래서 차단이 대기 요청을 끝내는 것과 겹쳐도 차단이 먼저면 404, 결정이 먼저면 결정이 남는다. 승인하면 요청자에게 승인 알림만 만들고 대상에게 새 팔로워 알림은 만들지 않는다. 거절과 취소는 알림이 없다.
     *
     * @throws ApiException 403 FORBIDDEN, 404 NOT_FOUND, 409 FOLLOW_REQUEST_RESOLVED
     */
    @Transactional
    public FollowRequestResponse decide(UUID profileId, UUID requestId, FollowDecision decision) {
        FollowRequest request = followRequestRepository.find(requestId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        request.authorize(profileId, decision);
        followRepository.lockPair(request.requesterId(), request.targetId());
        requireCounterpartReachable(profileId, request.counterpartOf(profileId));
        Instant now = clock.instant();
        if (followRequestRepository.resolve(requestId, decision.result(), now)) {
            if (decision == FollowDecision.APPROVE) {
                followRepository.insert(request.requesterId(), request.targetId(), now);
                notificationRepository.add(request.requesterId(), request.targetId(), NotificationKind.FOLLOW_REQUEST_APPROVED, requestId, now);
            }
        } else {
            // 갱신 0건: 이미 끝난 요청이다. 행이 사라졌다면(지금은 요청 행을 지우는 경로가 없다) 없는 요청과 같은 404로 답한다.
            followRequestRepository.find(requestId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND)).requireResolvedAs(decision);
        }
        return FollowRequestResponse.from(followRequestRepository.findEntry(requestId));
    }

    /**
     * 공개 전환의 자동 승인. 요청자에게 승인 알림만 만들고 새 팔로워 알림은 만들지 않는다(product-policy "팔로우와 요청 처리").
     * 프로필 행 잠금을 부르는 쪽이 쥐고 있어야 해서 트랜잭션이 없으면 예외를 낸다(MANDATORY).
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void approveAll(UUID targetId, Instant now) {
        followRequestRepository.approveAllPending(targetId, now);
    }

    /**
     * 상대 프로필이 삭제됐거나 계정이 활성이 아니거나 노출 제한이 있거나 어느 방향이든 차단이면 404.
     * 요청 목록과 알림에서도 그런 상대의 요청은 보이지 않는다(목록에서 빠지고 알림의 followRequestId가 null).
     * 차단하면 대기 요청을 같은 잠금 아래에서 끝내므로 대기 중인 요청에 차단이 겹치지 않지만, 승인은 잠근 뒤 다시 확인한다.
     */
    private void requireCounterpartReachable(UUID profileId, UUID counterpartId) {
        Relationship relationship = relationshipQuery.find(profileId, counterpartId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        relationship.requireAvailable();
        if (relationship.blockedByViewer() || relationship.blockingViewer()) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
    }
}
