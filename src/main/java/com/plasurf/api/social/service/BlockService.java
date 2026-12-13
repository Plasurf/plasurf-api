package com.plasurf.api.social.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.profile.dto.ProfilePageResponse;
import com.plasurf.api.social.entity.ListedProfile;
import com.plasurf.api.social.entity.ListedProfile.SortKey;
import com.plasurf.api.social.entity.Relationship;
import com.plasurf.api.social.repository.BlockRepository;
import com.plasurf.api.social.repository.FollowRepository;
import com.plasurf.api.social.repository.FollowRequestRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 차단 목록, 차단, 차단 해제.
 * 근거: plasurf-docs design/api/social.md "차단한 프로필 목록 조회", "프로필 차단", "프로필 차단 해제", "대상 확인과 반복 요청"
 *       (plasurf-docs PR #18, #19), design/data-model.md "profile_blocks", policies/product-policy.md "차단과 해제"
 */
@Service
@RequiredArgsConstructor
public class BlockService {

    /** 커서의 경로 구분값. 조회 조건이 없어 경로와 접근 주체만 대조한다. */
    static final String ROUTE = "GET /me/blocks";

    private final MemberPrincipalResolver memberPrincipalResolver;
    private final RelationshipTargets relationshipTargets;
    private final BlockRepository blockRepository;
    private final FollowRepository followRepository;
    private final FollowRequestRepository followRequestRepository;
    private final CursorCodec cursorCodec;
    private final Clock clock;

    /** @throws ApiException 400 INVALID_CURSOR */
    @Transactional(readOnly = true)
    public ProfilePageResponse list(UUID viewerId, String cursor, PageLimit limit) {
        CursorScope scope = CursorScope.of(ROUTE, viewerId);
        SortKey after = cursorCodec.decode(cursor, scope, SortKey.class).orElse(null);
        CursorPage<ListedProfile> page = CursorPage.of(blockRepository.findBlocked(viewerId, after, limit.fetchSize()), limit,
                last -> cursorCodec.encode(scope, last.sortKey()));
        return ProfilePageResponse.of(page.map(ListedProfile::toRef));
    }

    /**
     * 차단을 기록하고 같은 트랜잭션에서 두 방향의 팔로우, 친한 친구 지정, 대기 요청을 정리한다. 대기 요청은 CANCELED와 끝난 시각으로
     * 바꾸므로 이미 받은 요청 알림은 남고 followRequestId는 null이 된다(알림 조회가 PENDING만 연결한다). 알림은 만들지 않는다.
     * 이미 차단했어도 같은 정리를 하고 204다(처음 차단 시각은 유지).
     *
     * 팔로우 시작, 요청 결정과 같은 순서로 두 프로필을 먼저 잠근다(data-model "profile_blocks"). 잠그지 않으면 차단 전에 관계를 읽은
     * 팔로우나 승인이 차단 뒤에 관계를 만들어 차단 관계에 팔로우나 대기 요청이 남을 수 있다.
     *
     * @throws ApiException 403 FORBIDDEN(자기 자신), 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE(잠근 뒤 다시 확인), 404 NOT_FOUND(없거나 숨김)
     */
    @Transactional
    public void block(MemberPrincipal member, UUID targetId) {
        UUID viewerId = member.profileId();
        Relationship.rejectSelf(viewerId, targetId);
        followRepository.lockPair(viewerId, targetId);
        // 행위자의 프로필 삭제를 기다렸을 수 있다. 다시 보지 않으면 지운 프로필의 관계를 새로 만든다.
        memberPrincipalResolver.recheck(member);
        relationshipTargets.reachable(viewerId, targetId);
        Instant now = clock.instant();
        blockRepository.insert(viewerId, targetId, now);
        followRepository.deleteBothWays(viewerId, targetId);
        followRequestRepository.cancelPendingBetween(viewerId, targetId, now);
    }

    /**
     * 현재 프로필이 대상에게 건 차단만 지운다(대상이 건 차단은 그대로). 없어도 204. 이전 관계는 복구하지 않는다.
     * 다른 관계 API와 달리 숨김(계정 비활성, 노출 제한)이어도 처리한다: 차단 목록에 보이는 대상(삭제되지 않은 프로필)은 해제할 수 있어야
     * 한다(social.md "대상 확인과 반복 요청", plasurf-docs PR #23). 그래서 RelationshipTargets를 쓰지 않는다.
     *
     * @throws ApiException 403 FORBIDDEN(자기 자신), 404 NOT_FOUND(없거나 삭제)
     */
    @Transactional
    public void unblock(UUID viewerId, UUID targetId) {
        Relationship.rejectSelf(viewerId, targetId);
        if (!blockRepository.listable(targetId)) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
        blockRepository.delete(viewerId, targetId);
    }
}
