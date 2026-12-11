package com.plasurf.api.record.entity;

import com.plasurf.api.common.page.CursorKeys;
import java.time.Instant;
import java.util.UUID;

/**
 * 내 장소 기록 목록의 한 줄. 대표 리뷰 내용과 장소 요약은 따로 읽는다.
 * 근거: plasurf-docs design/data-model.md profile_places, design/api/places-and-records.md "장소 기록과 대표 리뷰 응답 형식"
 *
 * @param savedAt 저장하지 않았으면 null
 * @param savedIconCode profile_places.saved_icon_code. 고르지 않았으면 null
 * @param memo 없으면 null(공통 입력 기준: 정리 뒤 빈 선택 입력은 미입력으로 저장한다)
 * @param reviewId 현재 대표 리뷰가 없으면 null
 * @param reviewRestricted 대표 리뷰에 종료되지 않은 노출 제한이 직접 걸려 있는가. 리뷰가 없으면 false
 * @param updatedAt 기록 수정 시각
 */
public record MyPlaceRecord(UUID placeId, Instant savedAt, String savedIconCode, String memo, VisitStatus visitStatus,
        RecordVisibility visibility, UUID reviewId, boolean reviewRestricted, Instant updatedAt) {

    public boolean saved() {
        return savedAt != null;
    }

    /** 이 view의 정렬 순서에서 이 기록의 위치. 다음 페이지는 이 키 다음부터다. */
    public SortKey sortKey(RecordView view) {
        return new SortKey(view.ordersBySavedAt() ? savedAt : updatedAt, placeId);
    }

    /**
     * 커서에 담는 정렬 키(시각 내림차순, 같으면 장소 ID 내림차순). 시각이 저장 시각인지 기록 수정 시각인지는 커서 범위의 view가 정한다.
     * 생성자가 저장할 수 없는 시각을 거절한다(CursorKeys). 커서에서 읽을 때 던지면 400 INVALID_CURSOR다.
     */
    public record SortKey(Instant at, UUID placeId) {

        public SortKey {
            CursorKeys.requireStorable(at);
        }
    }
}
