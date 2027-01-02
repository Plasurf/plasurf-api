package com.plasurf.api.record.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.record.entity.RecordPatch.ExpectedReview;
import com.plasurf.api.record.entity.RecordPatch.ReviewEdit;
import com.plasurf.api.record.entity.RecordPatch.ReviewPatch;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 내 장소 기록 한 행의 바꿀 수 있는 값(기록 수정 시각 제외). 변경 요청을 적용한 최종 상태를 만들고 검증한다.
 * 근거: plasurf-docs design/api/places-and-records.md "내 장소 기록 변경", "변경 요청 필드", "리뷰 쓰기·수정·삭제",
 *       design/data-model.md profile_places
 *
 * 값이 같으면 equals가 참이다(별점은 소수 한 자리로 맞춘 값을 담는다). 부르는 쪽은 이것으로 실제 변경이 있었는지 본다.
 *
 * @param savedAt 저장하지 않았으면 null
 * @param review 대표 리뷰가 없으면 null
 */
public record PlaceRecordState(Instant savedAt, String savedIconCode, String memo, VisitStatus status, RecordVisibility visibility,
        Review review) {

    /**
     * @param rating 없으면 null. 소수 한 자리
     * @param text 없으면 null
     * @param photoIds 표시 순서대로. 없으면 빈 목록
     * @param createdAt 최초 작성 시각
     * @param updatedAt 작성 또는 마지막 내용 변경 시각
     */
    public record Review(UUID id, long version, BigDecimal rating, String text, List<UUID> photoIds, Instant createdAt, Instant updatedAt) {

        public Review {
            photoIds = List.copyOf(photoIds);
        }
    }

    /**
     * 리뷰 버전 확인. 새 리뷰(expected null)는 지금 리뷰가 없어야 하고, 기존 리뷰는 ID와 버전 문자열이 모두 같아야 한다.
     * 버전을 정수로 바꾸지 않고 문자열로 비교한다(common.yaml ContentVersion: 받은 문자열을 해석하지 않는다).
     *
     * @throws ApiException 409 REVIEW_CHANGED
     */
    public void requireReview(ExpectedReview expected) {
        boolean matches = expected == null ? review == null
                : review != null && review.id().equals(expected.id()) && Long.toString(review.version()).equals(expected.version());
        if (!matches) {
            throw new ApiException(ErrorCode.REVIEW_CHANGED);
        }
    }

    /**
     * 보낸 필드만 바꾼 최종 상태. 여러 필드를 한 번에 적용한 뒤 최종 상태를 검증한다.
     * 전제조건: 리뷰를 바꾸면 requireReview를 먼저 통과했다.
     *
     * - 저장: true를 다시 보내도 최초 저장 시각을 유지하고, 저장하지 않은 상태에서 true면 지금 시각이다. false는 저장 시각과 아이콘만 지운다.
     * - 리뷰: 아래 reviewAfter. 저장, 메모, 방문 상태, 공개 범위 변경은 리뷰 버전과 시각에 영향을 주지 않는다.
     * - 검증 순서는 문서의 "변경 후 상태(400 REVIEW_EMPTY, 아이콘 조건)" 순서다.
     *
     * @param newReviewId 새 리뷰를 만들 때만 부른다
     * @throws ApiException 400 REVIEW_EMPTY(새 리뷰의 내용이 모두 빔), 400 VALIDATION_FAILED(저장하지 않은 기록에 아이콘)
     */
    public PlaceRecordState apply(RecordPatch patch, Instant now, Supplier<UUID> newReviewId) {
        Instant nextSavedAt = savedAt;
        String nextIcon = savedIconCode;
        if (patch.saved() != null) {
            if (!patch.saved()) {
                nextSavedAt = null;
                nextIcon = null;
            } else if (nextSavedAt == null) {
                nextSavedAt = now;
            }
        }
        if (patch.savedIconCode() != null) {
            nextIcon = patch.savedIconCode().value();
        }
        Review nextReview = patch.review() == null ? review : reviewAfter(patch.review(), now, newReviewId);
        if (nextIcon != null && nextSavedAt == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return new PlaceRecordState(nextSavedAt, nextIcon, patch.memo() == null ? memo : patch.memo().value(),
                patch.visitStatus() == null ? status : patch.visitStatus(), patch.visibility() == null ? visibility : patch.visibility(),
                nextReview);
    }

    /**
     * - 삭제 요청(representativeReview: null)이거나, 기존 리뷰에 적용한 결과가 모두 비면 리뷰를 지운다.
     * - 새 리뷰: 보내지 않은 구성 요소는 없음. 모두 비면 REVIEW_EMPTY. 새 ID, 버전 1, 두 시각은 지금이다(삭제 뒤 다시 써도 새 ID).
     * - 기존 리뷰: 보내지 않은 구성 요소는 유지. 내용이나 사진 순서가 바뀌면 같은 ID와 최초 작성 시각에 버전을 하나 올리고 수정 시각을 지금으로,
     *   바뀌지 않으면 그대로 둔다(같은 값을 다시 보내도 버전을 올리지 않는다: data-model "실제로 바뀌면").
     */
    private Review reviewAfter(ReviewEdit edit, Instant now, Supplier<UUID> newReviewId) {
        if (edit.deletes()) {
            return null;
        }
        ReviewPatch content = edit.content();
        BigDecimal rating = content.rating() == null ? (review == null ? null : review.rating()) : content.rating().value();
        String text = content.text() == null ? (review == null ? null : review.text()) : content.text().value();
        List<UUID> photos = content.photoIds() == null ? (review == null ? List.of() : review.photoIds()) : content.photoIds().value();
        boolean empty = rating == null && text == null && photos.isEmpty();
        if (review == null) {
            if (empty) {
                throw new ApiException(ErrorCode.REVIEW_EMPTY);
            }
            return new Review(newReviewId.get(), 1, rating, text, photos, now, now);
        }
        if (empty) {
            return null;
        }
        if (sameRating(rating, review.rating()) && Objects.equals(text, review.text()) && photos.equals(review.photoIds())) {
            return review;
        }
        return new Review(review.id(), review.version() + 1, rating, text, photos, review.createdAt(), now);
    }

    private static boolean sameRating(BigDecimal a, BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }

    /** 이 상태에서 다음 상태로 갈 때 연결이 끊기는 리뷰 사진(리뷰 삭제 포함) */
    public List<UUID> photosRemovedBy(PlaceRecordState next) {
        List<UUID> before = review == null ? List.of() : review.photoIds();
        List<UUID> after = next.review() == null ? List.of() : next.review().photoIds();
        return before.stream().filter(id -> !after.contains(id)).toList();
    }

    /** 이 상태에서 다음 상태로 갈 때 리뷰 사진의 연결이나 순서가 바뀌는가 */
    public boolean photosChangedBy(PlaceRecordState next) {
        List<UUID> before = review == null ? List.of() : review.photoIds();
        List<UUID> after = next.review() == null ? List.of() : next.review().photoIds();
        return !before.equals(after);
    }
}
