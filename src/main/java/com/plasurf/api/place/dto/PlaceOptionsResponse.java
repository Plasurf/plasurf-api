package com.plasurf.api.place.dto;

import com.plasurf.api.place.entity.SavedPlaceIcon;
import java.util.Arrays;
import java.util.List;

/**
 * 근거: plasurf-docs design/api/openapi/member/places.yaml PlaceOptions, common.yaml PlaceCategory
 *
 * @param categories 활성 분류. 모양이 장소 요약의 대표 분류({ code, name, iconCode })와 같아 같은 record를 쓴다
 * @param savedPlaceIcons SavedPlaceIcon 선언 순서
 */
public record PlaceOptionsResponse(List<PlaceSummary.Category> categories, List<SavedPlaceIconOption> savedPlaceIcons) {

    public static PlaceOptionsResponse of(List<PlaceSummary.Category> categories) {
        return new PlaceOptionsResponse(List.copyOf(categories),
                Arrays.stream(SavedPlaceIcon.values()).map(icon -> new SavedPlaceIconOption(icon.code(), icon.label())).toList());
    }

    public record SavedPlaceIconOption(String code, String label) {
    }
}
