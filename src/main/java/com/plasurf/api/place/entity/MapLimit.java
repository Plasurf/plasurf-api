package com.plasurf.api.place.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;

/**
 * 지도 후보 상한. 커서 페이지의 limit(PageLimit)와 범위가 다르다.
 * 근거: plasurf-docs design/api/places-and-records.md "지도 안의 장소 조회"
 */
public record MapLimit(int value) {

    /** 기본값이자 상한. 근거: plasurf-docs design/api/places-and-records.md "지도 안의 장소 조회" */
    public static final int MAX = 200;
    private static final int MIN = 1;

    public MapLimit {
        if (value < MIN || value > MAX) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
    }

    public static MapLimit parse(String raw) {
        if (raw == null) {
            return new MapLimit(MAX);
        }
        try {
            return new MapLimit(Integer.parseInt(raw));
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
    }
}
