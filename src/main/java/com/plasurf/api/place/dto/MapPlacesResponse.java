package com.plasurf.api.place.dto;

import java.util.List;

/** 근거: plasurf-docs design/api/openapi/member/places.yaml MapPlaces */
public record MapPlacesResponse(List<PlaceSummary> items, boolean truncated) {
}
