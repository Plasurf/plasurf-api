package com.plasurf.api.record.dto;

import com.plasurf.api.record.entity.MyPlaceRecord;
import com.plasurf.api.record.entity.RecordVisibility;
import java.util.UUID;

/**
 * 현재 프로필의 장소 기록. 본인 기록이라 공개 범위와 노출 제한에 관계없이 내용을 준다.
 * 근거: plasurf-docs design/api/openapi/member/components.yaml PlaceRecord, design/api/places-and-records.md "장소 기록과 대표 리뷰 응답 형식"
 *
 * @param savedPlaceIconCode 고르지 않았으면 null
 * @param memo 없으면 null
 * @param visitStatus wantToGo, visited 또는 null
 * @param visibility public, closeFriends, private
 * @param representativeReview 리뷰가 없으면 null
 */
public record PlaceRecordView(UUID placeId, boolean saved, String savedPlaceIconCode, String memo, String visitStatus, String visibility,
        OwnReviewView representativeReview) {

    /**
     * 아직 기록이 없는 장소의 기본값. 공개 범위는 첫 생성 기본값인 public이다.
     * 근거: plasurf-docs design/api/places-and-records.md "내 장소 기록 조회"의 기본값 예시, "변경 요청 필드" visibility
     */
    public static PlaceRecordView empty(UUID placeId) {
        return new PlaceRecordView(placeId, false, null, null, null, RecordVisibility.PUBLIC.code(), null);
    }

    /** @param review 기록에 대표 리뷰가 없으면 null */
    public static PlaceRecordView of(MyPlaceRecord record, OwnReviewView review) {
        return new PlaceRecordView(record.placeId(), record.saved(), record.savedIconCode(), record.memo(), record.visitStatus().code(),
                record.visibility().code(), review);
    }
}
