package com.plasurf.api.social.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.Arrays;

/**
 * 팔로우 요청 목록의 방향. received는 현재 프로필이 받은 요청, sent는 보낸 요청이다.
 * 근거: plasurf-docs design/api/social.md "팔로우 요청 목록 조회", "목록"(direction이 없거나 빈 값이거나 정하지 않은 값이면 400)
 */
public enum FollowRequestDirection {

    RECEIVED("received"),
    SENT("sent");

    private final String apiValue;

    FollowRequestDirection(String apiValue) {
        this.apiValue = apiValue;
    }

    /**
     * @param value 쿼리 direction 원문. 보내지 않았으면 null
     * @throws ApiException 400 VALIDATION_FAILED: 없거나 빈 값이거나 정한 값이 아니다(필수 쿼리)
     */
    public static FollowRequestDirection parse(String value) {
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
