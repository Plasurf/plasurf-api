package com.plasurf.api.feed.service;

import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.feed.dto.FollowingReviewPageResponse;
import com.plasurf.api.feed.dto.FollowingReviewPageResponse.Item;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.place.service.PlaceSummaryService;
import com.plasurf.api.record.dto.RepresentativeReviewView;
import com.plasurf.api.record.entity.ReviewContent;
import com.plasurf.api.record.entity.ReviewSortKey;
import com.plasurf.api.record.repository.PlaceReviewQuery;
import com.plasurf.api.record.repository.ReviewContentQuery;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/feed-and-posts.md "지인 리뷰 피드 조회", design/api/README.md "페이지 조회" */
@Service
@RequiredArgsConstructor
public class FollowingReviewFeedService {

    /** 커서의 경로 구분값. 조회 조건이 없어 경로와 접근 주체(현재 프로필)만 대조한다. */
    static final String ROUTE = "GET /feed/following-reviews";

    private final PlaceReviewQuery placeReviewQuery;
    private final ReviewContentQuery reviewContentQuery;
    private final PlaceSummaryService placeSummaryService;
    private final CursorCodec cursorCodec;

    /**
     * 열람 판정, 내용, 장소 요약을 한 스냅샷에서 읽는다(HomeFeedService.list와 같은 이유).
     *
     * @throws com.plasurf.api.common.error.ApiException 400 INVALID_CURSOR
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public FollowingReviewPageResponse list(UUID viewerId, String cursor, PageLimit limit) {
        CursorScope scope = CursorScope.of(ROUTE, viewerId);
        ReviewSortKey after = cursorCodec.decode(cursor, scope, ReviewSortKey.class).orElse(null);
        CursorPage<ReviewSortKey> page = CursorPage.of(placeReviewQuery.findFollowingInAllPlaces(viewerId, after, limit.fetchSize()), limit,
                last -> cursorCodec.encode(scope, last));

        Map<UUID, ReviewContent> reviews = reviewContentQuery.findVisibilityChecked(page.items().stream().map(ReviewSortKey::id).toList());
        Set<UUID> placeIds = new HashSet<>();
        reviews.values().forEach(review -> placeIds.add(review.placeId()));
        Map<UUID, PlaceSummary> places = placeSummaryService.findForViewer(viewerId, placeIds);

        CursorPage<Item> items = page.map(key -> {
            ReviewContent review = require(reviews.get(key.id()));
            return new Item(require(places.get(review.placeId())), RepresentativeReviewView.of(review));
        });
        return new FollowingReviewPageResponse(items.items(), items.nextCursor());
    }

    /** 같은 스냅샷에서 판정한 리뷰라 내용과 장소가 있어야 한다. 없으면 데이터 불변식이 깨진 것이라 조용히 빼지 않는다. */
    private static <T> T require(T value) {
        if (value == null) {
            throw new IllegalStateException("판정한 리뷰의 내용이나 장소를 찾지 못했다");
        }
        return value;
    }
}
