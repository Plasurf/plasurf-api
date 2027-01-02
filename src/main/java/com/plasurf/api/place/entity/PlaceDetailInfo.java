package com.plasurf.api.place.entity;

import java.util.List;
import java.util.UUID;

/**
 * 장소 상세에 쓰는 공용 장소 정보. 회원 기준 표시(저장 표시, 관계 수)는 따로 읽는다. 조회 쿼리(PlaceDetailQuery)가 채운다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소 응답 형식"의 PlaceDetail, design/data-model.md places, place_photos,
 *       place_category_assignments, place_label_assignments
 *
 * @param description 관리자가 쓴 소개. 없으면 null
 * @param detailLocation places.detail_location. 없으면 null
 * @param businessStatus places.business_status(OPERATING, TEMPORARILY_CLOSED, CLOSED)
 * @param photoStorageKeys 공용 사진의 표시용 객체 키. 순번 순서(첫 번째가 대표)
 * @param categories 대표를 포함한 연결 카테고리
 */
public record PlaceDetailInfo(UUID id, String name, String description, String roadAddress, String lotAddress, String detailLocation,
        String sido, String sigungu, String eupmyeondong, double latitude, double longitude, PlaceCard.Category primaryCategory,
        String businessStatus, List<String> photoStorageKeys, List<PlaceCard.Category> categories, List<Label> labels) {

    public record Label(String code, String name) {
    }
}
