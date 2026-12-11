package com.plasurf.api.common.page;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;

/**
 * 커서 페이지의 크기.
 * 근거: plasurf-docs design/api/README.md "페이지 조회", design/api/openapi/common.yaml Limit
 *
 * 쿼리 값을 문자열로 받아 여기서 정수로 바꾼다. 정수가 아닌 값(빈 문자열, 소수, 여러 번 보낸 값)과 범위 밖 값을
 * 모두 같은 400 VALIDATION_FAILED로 돌려주려는 것이다.
 *
 * @param value 1~100
 */
public record PageLimit(int value) {

    public static final int MIN = 1;
    public static final int MAX = 100;
    public static final int DEFAULT = 20;

    public PageLimit {
        if (value < MIN || value > MAX) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
    }

    /** @param raw 쿼리의 limit 원문. 없으면(null) 기본값 */
    public static PageLimit parse(String raw) {
        if (raw == null) {
            return new PageLimit(DEFAULT);
        }
        try {
            return new PageLimit(Integer.parseInt(raw));
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
    }

    /** 다음 페이지가 있는지 알려고 한 건 더 읽는다(CursorPage.of). */
    public int fetchSize() {
        return value + 1;
    }
}
