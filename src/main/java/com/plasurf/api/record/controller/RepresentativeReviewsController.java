package com.plasurf.api.record.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.record.dto.RepresentativeReviewPageResponse;
import com.plasurf.api.record.dto.RepresentativeReviewView;
import com.plasurf.api.record.entity.ReviewListQuery;
import com.plasurf.api.record.service.PlaceReviewService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/places-and-records.md "장소의 대표 리뷰 목록 조회", "리뷰 ID로 대표 리뷰 조회", "대표 리뷰 사진 열람",
 *       openapi member/records.yaml listPlaceRepresentativeReviews, getRepresentativeReview, member/images.yaml getRepresentativeReviewPhoto.
 *       응답은 열람자마다 달라 캐시 금지다.
 */
@RestController
@RequiredArgsConstructor
public class RepresentativeReviewsController {

    private final PlaceReviewService placeReviewService;

    /**
     * 검사 순서: 인증(401) → limit → 조회 조건(scope, profileId, 작성자 지정의 페이지 옵션) → cursor → 장소(404)(문서).
     * 같은 쿼리를 여러 번 보내면 400(QueryParams).
     */
    @GetMapping(ApiPaths.V1 + "/places/{placeId}/representative-reviews")
    public ResponseEntity<RepresentativeReviewPageResponse> list(MemberPrincipal member, @PathVariable UUID placeId, HttpServletRequest request) {
        String rawLimit = QueryParams.single(request, "limit");
        PageLimit limit = PageLimit.parse(rawLimit);
        String rawScope = QueryParams.single(request, "scope");
        String rawProfileId = QueryParams.single(request, "profileId");
        String cursor = QueryParams.single(request, "cursor");
        ReviewListQuery query = ReviewListQuery.parse(rawScope, rawProfileId, rawLimit != null || cursor != null);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(placeReviewService.list(member.profileId(), placeId, query, cursor, limit));
    }

    @GetMapping(ApiPaths.V1 + "/representative-reviews/{reviewId}")
    public ResponseEntity<RepresentativeReviewView> find(MemberPrincipal member, @PathVariable UUID reviewId) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(placeReviewService.find(member.profileId(), reviewId));
    }

    @GetMapping(ApiPaths.V1 + "/representative-reviews/{reviewId}/photos/{mediaId}")
    public ResponseEntity<Void> photo(MemberPrincipal member, @PathVariable UUID reviewId, @PathVariable UUID mediaId) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.LOCATION, placeReviewService.photoUrl(member.profileId(), reviewId, mediaId))
                .build();
    }
}
