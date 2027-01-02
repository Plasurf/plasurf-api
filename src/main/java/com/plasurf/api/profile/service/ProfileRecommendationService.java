package com.plasurf.api.profile.service;

import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.profile.dto.ProfileRecommendationPageResponse;
import com.plasurf.api.profile.dto.ProfileRecommendationPageResponse.Item;
import com.plasurf.api.profile.entity.MutualFollowCandidate.SortKey;
import com.plasurf.api.profile.repository.ProfileRecommendationQuery;
import com.plasurf.api.profile.repository.ProfileRecommendationQuery.Found;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/profiles.md "추천 프로필 조회", design/api/README.md "페이지 조회" */
@Service
@RequiredArgsConstructor
public class ProfileRecommendationService {

    /** 커서의 경로 구분값. 조회 조건이 없어 경로와 접근 주체(현재 프로필)만 대조한다. */
    static final String ROUTE = "GET /discovery/profiles";

    private final ProfileRecommendationQuery query;
    private final CursorCodec cursorCodec;

    /**
     * 후보가 없으면 빈 목록이다(문서: 후보가 없으면 200과 빈 목록).
     *
     * @param viewerProfileId 현재 토큰의 프로필(계정과 프로필 확인은 MemberPrincipalResolver가 마쳤다)
     * @param cursor 쿼리의 cursor 원문. 없으면 null
     * @throws com.plasurf.api.common.error.ApiException 400 INVALID_CURSOR
     */
    @Transactional(readOnly = true)
    public ProfileRecommendationPageResponse list(UUID viewerProfileId, String cursor, PageLimit limit) {
        CursorScope scope = CursorScope.of(ROUTE, viewerProfileId);
        SortKey after = cursorCodec.decode(cursor, scope, SortKey.class).orElse(null);
        CursorPage<Item> page = CursorPage.of(query.findPage(viewerProfileId, after, limit.fetchSize()), limit,
                        (Found last) -> cursorCodec.encode(scope, last.candidate().sortKey()))
                .map(found -> new Item(found.view(), found.candidate().reason()));
        return new ProfileRecommendationPageResponse(page.items(), page.nextCursor());
    }
}
