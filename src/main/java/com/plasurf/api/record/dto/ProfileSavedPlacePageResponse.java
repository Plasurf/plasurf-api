package com.plasurf.api.record.dto;

import com.plasurf.api.place.dto.PlaceSummary;
import java.util.List;

/**
 * 근거: plasurf-docs design/api/openapi/member/profiles.yaml ProfileSavedPlacesPage
 *
 * @param nextCursor 다음 페이지가 없으면 null
 */
public record ProfileSavedPlacePageResponse(List<Item> items, String nextCursor) {

    public record Item(PlaceSummary place, String effectiveIconCode) {
    }
}
