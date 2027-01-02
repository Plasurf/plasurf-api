package com.plasurf.api.record.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;

/**
 * 장소를 저장한 프로필 목록의 조회 조건. 근거: plasurf-docs design/api/places-and-records.md "장소를 저장한 프로필 조회",
 * openapi member/places.yaml listPlaceSavers(scope enum visible, following, 기본값 visible)
 */
public enum SaverScope {
    /** 현재 프로필이 볼 수 있는 저장 전체. 장소 상세의 savedProfileCount와 같은 조건 */
    VISIBLE,
    /** 현재 프로필이 팔로우하는 프로필의 볼 수 있는 저장. 장소 상세의 followingSavedProfileCount와 같은 조건 */
    FOLLOWING;

    /**
     * 생략하면 visible이다. 빈 값이나 정하지 않은 값은 400이다(문서).
     *
     * @param raw 쿼리 원문. 보내지 않았으면 null
     * @throws ApiException 400 VALIDATION_FAILED
     */
    public static SaverScope parse(String raw) {
        if (raw == null) {
            return VISIBLE;
        }
        return switch (raw) {
            case "visible" -> VISIBLE;
            case "following" -> FOLLOWING;
            default -> throw new ApiException(ErrorCode.VALIDATION_FAILED);
        };
    }
}
