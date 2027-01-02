package com.plasurf.api.record.service;

import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.place.service.PlaceSummaryService;
import com.plasurf.api.record.dto.MyPlaceRecordPageResponse;
import com.plasurf.api.record.dto.MyPlaceRecordPageResponse.Item;
import com.plasurf.api.record.dto.OwnReviewView;
import com.plasurf.api.record.dto.PlaceRecordView;
import com.plasurf.api.record.entity.MyPlaceRecord;
import com.plasurf.api.record.entity.MyPlaceRecord.SortKey;
import com.plasurf.api.record.entity.MyPlaceRecordFilter;
import com.plasurf.api.record.entity.ReviewContent;
import com.plasurf.api.record.repository.MyPlaceRecordQuery;
import com.plasurf.api.record.repository.ReviewContentQuery;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/places-and-records.md "내 장소 기록 목록 조회", design/api/README.md "페이지 조회" */
@Service
@RequiredArgsConstructor
public class MyPlaceRecordsService {

    /** 커서의 경로 구분값. view와 필터는 조회 조건(MyPlaceRecordFilter.cursorConditions)으로 대조한다. */
    static final String ROUTE = "GET /me/place-records";

    private final MyPlaceRecordQuery myPlaceRecordQuery;
    private final ReviewContentQuery reviewContentQuery;
    private final PlaceSummaryService placeSummaryService;
    private final CursorCodec cursorCodec;

    /**
     * 기록 목록을 먼저 읽고 대표 리뷰 내용과 장소 요약을 ID로 한 번씩 모아 읽는다.
     * REPEATABLE READ인 이유는 홈 피드와 같다: 목록, 리뷰, 장소 요약이 같은 스냅샷을 보게 한다.
     *
     * 대표 리뷰는 ReviewContentQuery.findVisibilityChecked로 읽는다. 그 메서드는 열람 판정을 마친 ID를 받는데, 여기서 넘기는 리뷰는
     * 모두 현재 프로필 자신의 기록에서 나왔고 작성자는 공개 범위와 노출 제한에 관계없이 자기 리뷰를 본다
     * (product-policy "장소 저장 사실과 대표 리뷰": 작성자는 자신의 기록을 볼 수 있다). 그래서 판정을 통과한 것과 같다.
     *
     * @param viewerProfileId 현재 토큰의 프로필(계정과 프로필 확인은 MemberPrincipalResolver가 마쳤다)
     * @param cursor 쿼리의 cursor 원문. 없으면 null
     * @throws com.plasurf.api.common.error.ApiException 400 INVALID_CURSOR: 다른 view, 필터, 프로필에 발급된 커서 포함
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MyPlaceRecordPageResponse list(UUID viewerProfileId, MyPlaceRecordFilter filter, String cursor, PageLimit limit) {
        CursorScope scope = new CursorScope(ROUTE, filter.cursorConditions(), viewerProfileId);
        SortKey after = cursorCodec.decode(cursor, scope, SortKey.class).orElse(null);
        CursorPage<MyPlaceRecord> page = CursorPage.of(myPlaceRecordQuery.findPage(viewerProfileId, filter, after, limit.fetchSize()), limit,
                last -> cursorCodec.encode(scope, last.sortKey(filter.view())));

        List<UUID> reviewIds = page.items().stream().map(MyPlaceRecord::reviewId).filter(Objects::nonNull).toList();
        Map<UUID, ReviewContent> reviews = reviewContentQuery.findVisibilityChecked(reviewIds);
        Map<UUID, PlaceSummary> places = placeSummaryService.findForViewer(viewerProfileId,
                page.items().stream().map(MyPlaceRecord::placeId).toList());

        CursorPage<Item> items = page.map(record -> new Item(require(places.get(record.placeId())),
                PlaceRecordView.of(record, record.reviewId() == null ? null
                        : OwnReviewView.of(require(reviews.get(record.reviewId())), record.reviewRestricted()))));
        return new MyPlaceRecordPageResponse(items.items(), items.nextCursor());
    }

    /**
     * 같은 스냅샷에서 목록에 나온 기록이라 장소와 리뷰가 있어야 한다. 장소는 FK로, 대표 카테고리는 관리자 쓰기가 보장한다
     * (data-model place_category_assignments). 없으면 데이터 불변식이 깨진 것이라 조용히 빼지 않는다(홈 피드와 같다).
     */
    private static <T> T require(T value) {
        if (value == null) {
            throw new IllegalStateException("장소 기록의 장소나 대표 리뷰를 찾지 못했다");
        }
        return value;
    }
}
