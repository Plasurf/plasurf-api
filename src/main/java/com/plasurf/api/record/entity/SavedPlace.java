package com.plasurf.api.record.entity;

import java.time.Instant;
import java.util.UUID;

/**
 * 프로필이 저장한 장소 목록의 한 줄. 장소 요약은 따로 읽는다.
 * 근거: plasurf-docs design/api/profiles.md "프로필이 저장한 장소 조회", design/data-model.md profile_places
 *
 * @param savedIconCode profile_places.saved_icon_code. 고르지 않았으면 null
 */
public record SavedPlace(UUID placeId, Instant savedAt, String savedIconCode) {

    /** 저장 아이콘, 고르지 않았으면 대표 카테고리 아이콘 */
    public String effectiveIconCode(String categoryIconCode) {
        return savedIconCode != null ? savedIconCode : categoryIconCode;
    }

    /** 저장 시각 내림차순, 같으면 장소 ID 내림차순(문서). 내 장소 기록 목록과 같은 모양의 정렬 키를 쓴다. */
    public MyPlaceRecord.SortKey sortKey() {
        return new MyPlaceRecord.SortKey(savedAt, placeId);
    }
}
