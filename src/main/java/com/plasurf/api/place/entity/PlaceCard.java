package com.plasurf.api.place.entity;

import java.util.UUID;

/**
 * 장소 요약 한 장을 만드는 데 필요한 공용 장소 정보와 현재 프로필 기준의 저장 표시. 조회 쿼리(PlaceSummaryQuery)가 채운다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소 응답 형식", design/data-model.md places, place_photos, profile_places
 *
 * @param roadAddress 없으면 null
 * @param lotAddress 없으면 null
 * @param sido 확인되지 않았으면 null. sigungu, eupmyeondong도 같다
 * @param businessStatus places.business_status(OPERATING, TEMPORARILY_CLOSED, CLOSED)
 * @param photoStorageKey 첫 번째 공용 사진의 표시용 객체 키. 사진이 없으면 null
 * @param visitStatus 현재 프로필의 profile_places.status(NONE, WANT_TO_VISIT, VISITED). 기록이 없으면 null
 * @param savedProfileCount 현재 프로필이 볼 수 있는 저장의 프로필 수(현재 프로필 자신의 저장 포함)
 */
public record PlaceCard(UUID id, String name, String roadAddress, String lotAddress, String sido, String sigungu, String eupmyeondong,
        double latitude, double longitude, Category primaryCategory, String businessStatus, String photoStorageKey,
        boolean savedByMe, boolean savedByFollowing, long savedProfileCount, String visitStatus) {

    public record Category(String code, String name, String iconCode) {
    }
}
