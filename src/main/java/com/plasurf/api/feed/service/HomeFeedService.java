package com.plasurf.api.feed.service;

import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.feed.dto.HomeFeedPageResponse;
import com.plasurf.api.feed.dto.HomeFeedPageResponse.FeedItem;
import com.plasurf.api.feed.dto.HomeFeedPageResponse.PostItem;
import com.plasurf.api.feed.dto.HomeFeedPageResponse.ReviewItem;
import com.plasurf.api.feed.entity.FeedEntry;
import com.plasurf.api.feed.entity.FeedEntry.Kind;
import com.plasurf.api.feed.entity.FeedEntry.SortKey;
import com.plasurf.api.feed.repository.HomeFeedQuery;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.place.service.PlaceSummaryService;
import com.plasurf.api.post.dto.PostView;
import com.plasurf.api.post.entity.PostContent;
import com.plasurf.api.post.repository.PostContentQuery;
import com.plasurf.api.record.dto.RepresentativeReviewView;
import com.plasurf.api.record.entity.ReviewContent;
import com.plasurf.api.record.repository.ReviewContentQuery;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/feed-and-posts.md "홈 피드 조회", "피드 정렬과 하이라이트", design/api/README.md "페이지 조회" */
@Service
@RequiredArgsConstructor
public class HomeFeedService {

    /** 커서의 경로 구분값. 조회 조건이 없어 경로와 접근 주체(현재 프로필)만 대조한다. */
    static final String ROUTE = "GET /feed/home";

    private final HomeFeedQuery homeFeedQuery;
    private final PostContentQuery postContentQuery;
    private final ReviewContentQuery reviewContentQuery;
    private final PlaceSummaryService placeSummaryService;
    private final CursorCodec cursorCodec;

    /**
     * 항목 목록을 먼저 읽고(열람 판정 포함) 내용, 사진, 장소 요약을 ID로 한 번씩 모아 읽는다. 카드마다 쿼리를 보내지 않는다.
     *
     * REPEATABLE READ인 이유: 여러 쿼리가 같은 스냅샷을 보게 한다. 기본(READ COMMITTED)이면 목록을 읽은 뒤 삭제된 게시글이
     * 내용 조회에서 빠지거나, 목록에서 판정한 열람 조건과 다른 시점의 내용이 섞일 수 있다.
     *
     * @param viewerProfileId 현재 토큰의 프로필(계정과 프로필 확인은 MemberPrincipalResolver가 마쳤다)
     * @param cursor 쿼리의 cursor 원문. 없으면 null
     * @throws com.plasurf.api.common.error.ApiException 400 INVALID_CURSOR
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public HomeFeedPageResponse list(UUID viewerProfileId, String cursor, PageLimit limit) {
        CursorScope scope = CursorScope.of(ROUTE, viewerProfileId);
        SortKey after = cursorCodec.decode(cursor, scope, SortKey.class).orElse(null);
        CursorPage<FeedEntry> page = CursorPage.of(homeFeedQuery.findPage(viewerProfileId, after, limit.fetchSize()), limit,
                last -> cursorCodec.encode(scope, last.sortKey()));

        Map<UUID, PostContent> posts = postContentQuery.findVisibilityChecked(idsOf(page.items(), Kind.POST));
        Map<UUID, ReviewContent> reviews = reviewContentQuery.findVisibilityChecked(idsOf(page.items(), Kind.REVIEW));
        Set<UUID> placeIds = new HashSet<>();
        posts.values().forEach(post -> placeIds.add(post.placeId()));
        reviews.values().forEach(review -> placeIds.add(review.placeId()));
        Map<UUID, PlaceSummary> places = placeSummaryService.findForViewer(viewerProfileId, placeIds);

        CursorPage<FeedItem> items = page.map(entry -> switch (entry.kind()) {
            case POST -> {
                PostContent post = require(posts.get(entry.id()));
                yield PostItem.of(PostView.of(post, require(places.get(post.placeId()))));
            }
            case REVIEW -> {
                ReviewContent review = require(reviews.get(entry.id()));
                yield ReviewItem.of(require(places.get(review.placeId())), RepresentativeReviewView.of(review));
            }
        });
        return new HomeFeedPageResponse(items.items(), items.nextCursor());
    }

    private static List<UUID> idsOf(List<FeedEntry> entries, Kind kind) {
        return entries.stream().filter(entry -> entry.kind() == kind).map(FeedEntry::id).toList();
    }

    /**
     * 같은 스냅샷에서 목록에 나온 항목이라 내용과 장소가 있어야 한다. 장소는 FK로, 대표 카테고리는 관리자 쓰기가 보장한다
     * (data-model place_category_assignments). 없으면 데이터 불변식이 깨진 것이라 조용히 빼지 않는다.
     */
    private static <T> T require(T value) {
        if (value == null) {
            throw new IllegalStateException("피드 항목의 내용이나 장소를 찾지 못했다");
        }
        return value;
    }
}
