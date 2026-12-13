package com.plasurf.api.social.service;

import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.profile.dto.ProfilePageResponse;
import com.plasurf.api.profile.service.ProfileViewService;
import com.plasurf.api.social.entity.ConnectionDirection;
import com.plasurf.api.social.entity.ListedProfile;
import com.plasurf.api.social.entity.ListedProfile.SortKey;
import com.plasurf.api.social.repository.ConnectionQuery;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/profiles.md "팔로워와 팔로잉 목록 조회" */
@Service
@RequiredArgsConstructor
public class ProfileConnectionService {

    /** 커서의 경로 구분값. 프로필 ID까지 넣어 다른 프로필의 커서를 거절한다. */
    static final String ROUTE = "profiles/{id}/connections:";

    private final ConnectionQuery connectionQuery;
    private final ProfileViewService profileViewService;
    private final CursorCodec cursorCodec;

    /**
     * 검사 순서(limit, direction은 컨트롤러가 마쳤다): cursor(400 INVALID_CURSOR) → 프로필(404) → 목록 열람 권한(403).
     * REPEATABLE READ인 이유: 권한 확인과 목록이 같은 스냅샷을 봐야, 사이에 차단되거나 비공개로 바뀐 목록이 나가지 않는다.
     *
     * @throws com.plasurf.api.common.error.ApiException 400 INVALID_CURSOR, 403 FORBIDDEN, 404 NOT_FOUND
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProfilePageResponse list(UUID viewerId, UUID targetId, ConnectionDirection direction, String cursor, PageLimit limit) {
        CursorScope scope = new CursorScope(ROUTE + targetId, Map.of("direction", direction.apiValue()), viewerId);
        SortKey after = cursorCodec.decode(cursor, scope, SortKey.class).orElse(null);
        profileViewService.requireListAccess(viewerId, targetId);
        CursorPage<ListedProfile> page = CursorPage.of(
                connectionQuery.findPage(viewerId, targetId, direction, after, limit.fetchSize()), limit,
                last -> cursorCodec.encode(scope, last.sortKey()));
        return ProfilePageResponse.of(page.map(ListedProfile::toRef));
    }
}
