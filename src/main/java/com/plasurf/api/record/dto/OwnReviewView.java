package com.plasurf.api.record.dto;

import com.plasurf.api.record.entity.ReviewContent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 작성자 본인이 읽는 대표 리뷰(OwnReview = ReviewContent + restricted). 다른 회원용 RepresentativeReviewView와 달리 author, placeId가
 * 없고 작성자 전용 제한 정보 restricted가 있다. 내용 필드(사진 경로, version 표현)는 같은 규칙이다.
 * 근거: plasurf-docs design/api/openapi/member/components.yaml OwnReview, ReviewContent, PlaceRecord,
 *       design/api/places-and-records.md "장소 기록과 대표 리뷰 응답 형식"
 *
 * @param rating 없으면 null
 * @param text 본문이 없으면 null
 * @param version profile_places.review_version의 문자열 표현(ContentVersion). 다른 회원에게 주는 값과 같다
 * @param restricted 이 리뷰에 종료되지 않은 노출 제한이 직접 걸려 있는가
 */
public record OwnReviewView(UUID id, BigDecimal rating, String text, List<ReviewPhoto> photos, Instant createdAt, Instant updatedAt,
        String version, boolean restricted) {

    public static OwnReviewView of(ReviewContent review, boolean restricted) {
        return new OwnReviewView(review.id(), review.rating(), review.text(),
                review.photoMediaIds().stream().map(media -> ReviewPhoto.of(review.id(), media)).toList(),
                review.createdAt(), review.updatedAt(), Long.toString(review.version()), restricted);
    }
}
