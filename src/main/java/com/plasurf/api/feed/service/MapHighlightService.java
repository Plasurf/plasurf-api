package com.plasurf.api.feed.service;

import com.plasurf.api.feed.dto.MapHighlight;
import com.plasurf.api.feed.dto.MapHighlightsResponse;
import com.plasurf.api.feed.repository.MapHighlightQuery;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.place.entity.MapArea;
import com.plasurf.api.place.service.PlaceSummaryService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/feed-and-posts.md "지도 하이라이트 조회" */
@Service
@RequiredArgsConstructor
public class MapHighlightService {

    /** 종류별 상한. 근거: plasurf-docs design/api/feed-and-posts.md "지도 하이라이트 조회" */
    private static final int KIND_LIMIT = 20;
    /** NEW와 HOT의 최근 7일. 경계 시각을 포함한다. 근거: plasurf-docs design/api/feed-and-posts.md "지도 하이라이트 조회" */
    private static final Duration RECENT = Duration.ofHours(168);
    /** OPEN의 최근 30일. 근거: plasurf-docs design/api/feed-and-posts.md "지도 하이라이트 조회" */
    private static final int OPEN_DAYS = 30;
    private static final ZoneId OPEN_ZONE = ZoneId.of("Asia/Seoul");
    /** HOT 후보의 최소 저장 프로필 수. 근거: plasurf-docs policies/product-policy.md "NEW·OPEN·HOT과 추천" */
    private static final int HOT_MIN_SAVES = 5;

    private final MapHighlightQuery mapHighlightQuery;
    private final PlaceSummaryService placeSummaryService;
    private final Clock clock;

    /**
     * 종류마다 상한보다 한 건 더 읽어 truncated를 정한다. 기준 시각은 한 번만 읽는다.
     * REPEATABLE READ인 이유: 고른 장소와 요약이 같은 스냅샷을 보게 한다.
     *
     * @param viewerProfileId 비회원이면 null. 그러면 open만 준다
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MapHighlightsResponse find(UUID viewerProfileId, MapArea area) {
        Instant now = clock.instant();
        Instant since = now.minus(RECENT);
        LocalDate today = LocalDate.ofInstant(now, OPEN_ZONE);
        int fetchSize = KIND_LIMIT + 1;
        boolean member = viewerProfileId != null;

        List<MapHighlightQuery.NewReview> reviews = member
                ? mapHighlightQuery.findNew(viewerProfileId, area, since, now, fetchSize) : List.of();
        List<MapHighlightQuery.Opened> opened = mapHighlightQuery.findOpen(area, today.minusDays(OPEN_DAYS), today, fetchSize);
        List<MapHighlightQuery.Popular> popular = member
                ? mapHighlightQuery.findHot(viewerProfileId, area, since, now, HOT_MIN_SAVES, fetchSize) : List.of();
        boolean truncated = Stream.of(reviews, opened, popular).anyMatch(found -> found.size() > KIND_LIMIT);
        reviews = limited(reviews);
        opened = limited(opened);
        popular = limited(popular);

        // 같은 장소가 여러 종류에 나올 수 있어 요약은 장소마다 한 번만 읽는다.
        List<UUID> placeIds = Stream.of(reviews.stream().map(MapHighlightQuery.NewReview::placeId),
                        opened.stream().map(MapHighlightQuery.Opened::placeId), popular.stream().map(MapHighlightQuery.Popular::placeId))
                .flatMap(Function.identity()).distinct().toList();
        Map<UUID, PlaceSummary> places = placeSummaryService.findInOrder(viewerProfileId, placeIds).stream()
                .collect(Collectors.toMap(PlaceSummary::id, Function.identity()));

        List<MapHighlight> items = new ArrayList<>();
        reviews.forEach(r -> items.add(new MapHighlight.New(places.get(r.placeId()), r.reviewId(), r.createdAt())));
        opened.forEach(o -> items.add(new MapHighlight.Open(places.get(o.placeId()), o.openedOn())));
        popular.forEach(p -> items.add(new MapHighlight.Hot(places.get(p.placeId()), p.weeklySaves())));
        return new MapHighlightsResponse(items, truncated);
    }

    private static <T> List<T> limited(List<T> found) {
        return found.size() > KIND_LIMIT ? found.subList(0, KIND_LIMIT) : found;
    }
}
