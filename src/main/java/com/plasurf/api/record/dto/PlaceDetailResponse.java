package com.plasurf.api.record.dto;

import com.plasurf.api.place.dto.PlaceDetailViewer;
import com.plasurf.api.place.dto.PlacePublicDetail;

/**
 * 근거: plasurf-docs design/api/openapi/member/places.yaml PlaceDetail, design/api/places-and-records.md "장소 응답 형식"
 *
 * @param viewer 비회원이면 null
 * @param myRecord 비회원이거나 현재 프로필의 기록이 없으면 null
 */
public record PlaceDetailResponse(PlacePublicDetail place, PlaceDetailViewer viewer, PlaceRecordView myRecord) {
}
