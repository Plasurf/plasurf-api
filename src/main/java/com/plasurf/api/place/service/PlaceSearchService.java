package com.plasurf.api.place.service;

import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.place.dto.PlacePageResponse;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.place.entity.PlaceSearchFilter;
import com.plasurf.api.place.repository.PlaceSearchQuery;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/places-and-records.md "장소 검색", design/api/README.md "페이지 조회" */
@Service
@RequiredArgsConstructor
public class PlaceSearchService {

    static final String ROUTE = "GET /places";

    private final PlaceSearchQuery placeSearchQuery;
    private final PlaceSummaryService placeSummaryService;
    private final CursorCodec cursorCodec;

    /**
     * REPEATABLE READ인 이유: 검색 결과와 장소 요약이 같은 스냅샷을 보게 한다.
     *
     * @param viewerProfileId 비회원이면 null
     * @throws com.plasurf.api.common.error.ApiException 400 INVALID_CURSOR: 다른 조건이나 접근 주체에 발급된 커서 포함
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PlacePageResponse search(UUID viewerProfileId, PlaceSearchFilter filter, String cursor, PageLimit limit) {
        CursorScope scope = new CursorScope(ROUTE, filter.cursorConditions(), viewerProfileId);
        PlaceSearchQuery.SortKey after = cursorCodec.decode(cursor, scope, PlaceSearchQuery.SortKey.class).orElse(null);
        List<PlaceSearchQuery.Row> rows = filter.matchesNothing() ? List.of()
                : placeSearchQuery.findPage(filter, after, limit.fetchSize());
        CursorPage<PlaceSearchQuery.Row> page = CursorPage.of(rows, limit, last -> cursorCodec.encode(scope, last.sortKey()));

        List<PlaceSummary> items = placeSummaryService.findInOrder(viewerProfileId,
                page.items().stream().map(PlaceSearchQuery.Row::id).toList());
        return new PlacePageResponse(items, page.nextCursor());
    }
}
