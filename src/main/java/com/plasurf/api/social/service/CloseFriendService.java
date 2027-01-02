package com.plasurf.api.social.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.profile.dto.ProfilePageResponse;
import com.plasurf.api.social.entity.ListedProfile;
import com.plasurf.api.social.entity.ListedProfile.SortKey;
import com.plasurf.api.social.repository.FollowRepository;
import java.time.Clock;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 친한 친구 목록, 지정, 해제.
 * 근거: plasurf-docs design/api/social.md "친한 친구 목록 조회", "친한 친구 지정", "친한 친구 해제", "대상 확인과 반복 요청", "목록",
 *       policies/product-policy.md "공개 설정 변경과 친한 친구"
 */
@Service
@RequiredArgsConstructor
public class CloseFriendService {

    /** 커서의 경로 구분값. 조회 조건이 없어 경로와 접근 주체만 대조한다. */
    static final String ROUTE = "GET /me/close-friends";

    private final RelationshipTargets relationshipTargets;
    private final FollowRepository followRepository;
    private final CursorCodec cursorCodec;
    private final Clock clock;

    /** @throws ApiException 400 INVALID_CURSOR */
    @Transactional(readOnly = true)
    public ProfilePageResponse list(UUID viewerId, String cursor, PageLimit limit) {
        CursorScope scope = CursorScope.of(ROUTE, viewerId);
        SortKey after = cursorCodec.decode(cursor, scope, SortKey.class).orElse(null);
        CursorPage<ListedProfile> page = CursorPage.of(followRepository.findCloseFriends(viewerId, after, limit.fetchSize()), limit,
                last -> cursorCodec.encode(scope, last.sortKey()));
        return ProfilePageResponse.of(page.map(ListedProfile::toRef));
    }

    /**
     * 확인 순서: 자기 자신(403) → 없거나 숨김(404) → 어느 방향이든 차단(403) → 팔로우하지 않음(403). 이미 지정했으면 그대로 204.
     *
     * 잠그지 않는 이유: 지정은 팔로우 행 하나를 조건부로 바꾸는 UPDATE라, 사이에 해제나 차단이 행을 지우면 0건이 되어 403이다.
     * 차단이 뒤에 오면 차단이 행을 지운다. 어느 순서든 차단 관계에 지정이 남지 않는다.
     *
     * @throws ApiException 403 FORBIDDEN, 404 NOT_FOUND
     */
    @Transactional
    public void designate(UUID viewerId, UUID targetId) {
        relationshipTargets.reachable(viewerId, targetId).requireNotBlocked();
        if (!followRepository.designateCloseFriend(viewerId, targetId, clock.instant())) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
    }

    /**
     * 지정만 지우고 팔로우는 유지한다. 지정이 없어도 204다. 차단 관계여도 막지 않는다.
     *
     * @throws ApiException 403 FORBIDDEN(자기 자신), 404 NOT_FOUND(없거나 숨김)
     */
    @Transactional
    public void remove(UUID viewerId, UUID targetId) {
        relationshipTargets.reachable(viewerId, targetId);
        followRepository.clearCloseFriend(viewerId, targetId);
    }
}
