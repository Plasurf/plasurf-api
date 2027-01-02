package com.plasurf.api.record.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.infra.storage.MemberImageUrls;
import com.plasurf.api.place.service.PlaceDetailPartsService;
import com.plasurf.api.record.dto.RepresentativeReviewPageResponse;
import com.plasurf.api.record.dto.RepresentativeReviewView;
import com.plasurf.api.record.entity.ReviewContent;
import com.plasurf.api.record.entity.ReviewListQuery;
import com.plasurf.api.record.entity.ReviewSortKey;
import com.plasurf.api.record.repository.PlaceReviewQuery;
import com.plasurf.api.record.repository.ReviewContentQuery;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 다른 회원의 대표 리뷰 읽기. 근거: plasurf-docs design/api/places-and-records.md "장소의 대표 리뷰 목록 조회", "리뷰 ID로 대표 리뷰 조회"
 *
 * 열람 판정(PlaceReviewQuery)과 내용 읽기(ReviewContentQuery)를 한 스냅샷(REPEATABLE_READ)에서 해, 사이에 바뀐 리뷰가 응답에 섞이지 않게 한다.
 */
@Service
@RequiredArgsConstructor
public class PlaceReviewService {

    /** 커서의 경로 구분값. 장소 ID까지 넣어 다른 장소의 커서를 거절한다. 작성자 지정 조회는 커서를 쓰지 않는다. */
    static final String ROUTE = "places/{id}/representative-reviews:";

    private final PlaceReviewQuery placeReviewQuery;
    private final ReviewContentQuery reviewContentQuery;
    private final PlaceDetailPartsService placeDetailPartsService;
    private final CursorCodec cursorCodec;
    private final MemberImageUrls memberImageUrls;

    /**
     * 검사 순서(limit, 조회 조건은 컨트롤러가 마쳤다): cursor(400 INVALID_CURSOR) → 장소(404).
     * 작성자 지정 조회는 읽을 수 있는 리뷰가 없으면(없는 프로필 포함) 빈 목록이다.
     *
     * @throws ApiException 400 INVALID_CURSOR, 404 NOT_FOUND
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RepresentativeReviewPageResponse list(UUID viewerId, UUID placeId, ReviewListQuery query, String cursor, PageLimit limit) {
        if (!query.following()) {
            placeDetailPartsService.requireExists(placeId);
            List<UUID> ids = placeReviewQuery.findByAuthor(viewerId, placeId, query.author()).map(List::of).orElse(List.of());
            return new RepresentativeReviewPageResponse(views(ids), null);
        }
        CursorScope scope = new CursorScope(ROUTE + placeId, Map.of("scope", "following"), viewerId);
        ReviewSortKey after = cursorCodec.decode(cursor, scope, ReviewSortKey.class).orElse(null);
        placeDetailPartsService.requireExists(placeId);
        CursorPage<ReviewSortKey> page = CursorPage.of(placeReviewQuery.findFollowing(viewerId, placeId, after, limit.fetchSize()), limit,
                last -> cursorCodec.encode(scope, last));
        return new RepresentativeReviewPageResponse(views(page.items().stream().map(ReviewSortKey::id).toList()), page.nextCursor());
    }

    /** @throws ApiException 404 NOT_FOUND(없음, 삭제, 현재 프로필이 읽을 수 없음) */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public RepresentativeReviewView find(UUID viewerId, UUID reviewId) {
        UUID id = placeReviewQuery.findById(viewerId, reviewId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        return views(List.of(id)).getFirst();
    }

    /**
     * @return 리뷰에 붙은 사진의 서명 주소
     * @throws ApiException 404 NOT_FOUND(리뷰를 읽을 수 없거나 이 리뷰에 붙은 READY 사진이 아님), 503 SERVICE_UNAVAILABLE(서명 설정 없음)
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String photoUrl(UUID viewerId, UUID reviewId, UUID mediaId) {
        String key = placeReviewQuery.findById(viewerId, reviewId)
                .flatMap(id -> reviewContentQuery.findVisibilityCheckedPhotoKey(id, mediaId))
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        return memberImageUrls.download(key).orElseThrow(() -> new ApiException(ErrorCode.SERVICE_UNAVAILABLE));
    }

    /** 열람 판정을 통과한 ID 순서대로 내용을 붙인다. 같은 스냅샷이라 판정한 리뷰는 반드시 있다. */
    private List<RepresentativeReviewView> views(List<UUID> visibilityCheckedIds) {
        Map<UUID, ReviewContent> contents = reviewContentQuery.findVisibilityChecked(visibilityCheckedIds);
        return visibilityCheckedIds.stream().map(id -> {
            ReviewContent content = contents.get(id);
            if (content == null) {
                throw new IllegalStateException("같은 스냅샷에서 판정한 리뷰를 찾지 못했다: " + id);
            }
            return RepresentativeReviewView.of(content);
        }).toList();
    }
}
