package com.plasurf.api.place.dto;

import java.util.List;

/** 근거: plasurf-docs design/api/openapi/member/components.yaml PlacePage */
public record PlacePageResponse(List<PlaceSummary> items, String nextCursor) {
}
