package com.plasurf.api.feed.service;

import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.feed.repository.PlaceRecommendationQuery;
import com.plasurf.api.feed.repository.PlaceRecommendationQuery.SortKey;
import com.plasurf.api.place.dto.PlacePageResponse;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.place.service.PlaceSummaryService;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/feed-and-posts.md "추천 장소 조회", design/api/README.md "페이지 조회" */
@Service
@RequiredArgsConstructor
public class PlaceRecommendationService {

    static final String ROUTE = "GET /discovery/places";
    /**
     * 추천 후보의 최소 저장 프로필 수. 근거: plasurf-docs design/api/feed-and-posts.md "추천 장소 조회"
     * HOT의 최소 수와 값이 같아도 따로 둔다. 문서에서 각각 바꿀 수 있는 운영값이다.
     */
    private static final int MIN_SAVES = 5;

    private final PlaceRecommendationQuery query;
    private final PlaceSummaryService placeSummaryService;
    private final CursorCodec cursorCodec;

    /**
     * 비회원은 커서만 검사하고 집계하지 않는다(문서: 비회원에게는 저장 기록으로 만든 순서를 제공하지 않는다).
     * REPEATABLE READ인 이유: 고른 장소와 요약이 같은 스냅샷을 보게 한다.
     *
     * @param viewerProfileId 비회원이면 null
     * @throws com.plasurf.api.common.error.ApiException 400 INVALID_CURSOR
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PlacePageResponse list(UUID viewerProfileId, String cursor, PageLimit limit) {
        CursorScope scope = CursorScope.of(ROUTE, viewerProfileId);
        SortKey after = cursorCodec.decode(cursor, scope, SortKey.class).orElse(null);
        if (viewerProfileId == null) {
            return new PlacePageResponse(List.of(), null);
        }
        CursorPage<SortKey> page = CursorPage.of(query.findPage(viewerProfileId, after, MIN_SAVES, limit.fetchSize()), limit,
                last -> cursorCodec.encode(scope, last));
        List<PlaceSummary> items = placeSummaryService.findInOrder(viewerProfileId, page.items().stream().map(SortKey::id).toList());
        return new PlacePageResponse(items, page.nextCursor());
    }
}
