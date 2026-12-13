package com.plasurf.api.social.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.Arrays;

/**
 * 관계 목록의 방향. followers는 대상을 팔로우하는 프로필, following은 대상이 팔로우하는 프로필이다.
 * 근거: plasurf-docs design/api/profiles.md "팔로워와 팔로잉 목록 조회"
 */
public enum ConnectionDirection {

    FOLLOWERS("followers"),
    FOLLOWING("following");

    private final String apiValue;

    ConnectionDirection(String apiValue) {
        this.apiValue = apiValue;
    }

    /**
     * @param value 쿼리 direction 원문. 보내지 않았으면 null
     * @throws ApiException 400 VALIDATION_FAILED: 없거나 빈 값이거나 정한 값이 아니다(필수 쿼리)
     */
    public static ConnectionDirection parse(String value) {
        return Arrays.stream(values())
                .filter(direction -> direction.apiValue.equals(value))
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.VALIDATION_FAILED));
    }

    /** 커서 범위의 조회 조건 값 */
    public String apiValue() {
        return apiValue;
    }
}
