package com.plasurf.api.record.dto;

import com.plasurf.api.profile.dto.ProfileRef;
import com.plasurf.api.record.entity.ReviewContent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 다른 회원이 읽는 대표 리뷰(RepresentativeReview = ReviewContent + author, placeId).
 * 근거: plasurf-docs design/api/openapi/member/components.yaml RepresentativeReview, ReviewContent,
 *       design/api/places-and-records.md "장소 기록과 대표 리뷰 응답 형식"(메모, 방문 상태, 작성자 전용 제한 정보는 반환하지 않는다)
 *
 * @param rating 없으면 null
 * @param text 본문이 없으면 null
 * @param version profile_places.review_version의 문자열 표현(ContentVersion)
 */
public record RepresentativeReviewView(UUID id, BigDecimal rating, String text, List<ReviewPhoto> photos, Instant createdAt,
        Instant updatedAt, String version, ProfileRef author, UUID placeId) {

    public static RepresentativeReviewView of(ReviewContent review) {
        return new RepresentativeReviewView(review.id(), review.rating(), review.text(),
                review.photoMediaIds().stream().map(media -> ReviewPhoto.of(review.id(), media)).toList(),
                review.createdAt(), review.updatedAt(), Long.toString(review.version()),
                ProfileRef.of(review.author().id(), review.author().username(), review.author().nickname(), review.author().photoMediaId()),
                review.placeId());
    }
}
