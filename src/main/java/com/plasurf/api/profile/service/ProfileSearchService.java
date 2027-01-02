package com.plasurf.api.profile.service;

import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.profile.dto.ProfilePageResponse;
import com.plasurf.api.profile.dto.ProfileRef;
import com.plasurf.api.profile.entity.UsernameQuery;
import com.plasurf.api.profile.repository.ProfileSearchQuery;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/profiles.md "프로필 검색", design/api/README.md "페이지 조회" */
@Service
@RequiredArgsConstructor
public class ProfileSearchService {

    /** 커서의 경로 구분값. 검색어는 조회 조건으로 대조한다. */
    static final String ROUTE = "GET /profiles";

    private final ProfileSearchQuery profileSearchQuery;
    private final CursorCodec cursorCodec;

    /** @throws com.plasurf.api.common.error.ApiException 400 INVALID_CURSOR: 다른 검색어나 프로필에 발급된 커서 포함 */
    @Transactional(readOnly = true)
    public ProfilePageResponse search(UUID viewerId, UsernameQuery query, String cursor, PageLimit limit) {
        CursorScope scope = new CursorScope(ROUTE, Map.of("q", query.value()), viewerId);
        UsernameQuery.SortKey after = cursorCodec.decode(cursor, scope, UsernameQuery.SortKey.class).orElse(null);
        List<ProfileRef> found = query.canMatch() ? profileSearchQuery.findPage(viewerId, query, after, limit.fetchSize()) : List.of();
        return ProfilePageResponse.of(CursorPage.of(found, limit,
                last -> cursorCodec.encode(scope, new UsernameQuery.SortKey(last.username()))));
    }
}
