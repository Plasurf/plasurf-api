package com.plasurf.api.place.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;

/** 근거: plasurf-docs design/api/openapi/member/places.yaml listMapPlaces scope */
public enum MapScope {

    /** scope 생략: 일반 탐색 */
    DISCOVERY,
    /** 팔로우한 프로필의 볼 수 있는 저장 */
    FOLLOWING;

    private static final String FOLLOWING_CODE = "following";

    /** @throws ApiException 400 VALIDATION_FAILED: 정하지 않은 값(빈 값 포함) */
    public static MapScope parse(String raw) {
        if (raw == null) {
            return DISCOVERY;
        }
        if (FOLLOWING_CODE.equals(raw)) {
            return FOLLOWING;
        }
        throw new ApiException(ErrorCode.VALIDATION_FAILED);
    }
}
