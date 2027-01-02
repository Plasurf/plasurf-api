package com.plasurf.api.common.web;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;

/**
 * 목록 쿼리를 요청의 원문 값 목록으로 읽는다. 같은 쿼리를 여러 번 보내면 400 VALIDATION_FAILED다.
 *
 * 이유: @RequestParam 문자열 인자는 여러 번 보낸 값을 Spring이 쉼표로 이어 붙여 넘기고(중복인지 알 수 없다), 배열 인자는 값 하나인
 *       "a,b"를 쉼표로 나눈다. 이어 붙인 cursor가 INVALID_CURSOR가 됐다(PR #59 리뷰). 내 장소 기록 목록에서 처음 쓰고
 *       관계 목록(plasurf-docs design/api/social.md "목록")이 같은 기준이라 여기로 옮겼다.
 * 주의: 검사 순서(401 → limit → 조회 조건 → cursor)는 부르는 쪽이 이 메서드를 부르는 순서로 정한다.
 */
public final class QueryParams {

    private QueryParams() {
    }

    /**
     * @return 쿼리 원문 값. 보내지 않았으면 null
     * @throws ApiException 400 VALIDATION_FAILED: 같은 이름을 여러 번 보냈다
     */
    public static String single(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        if (values == null) {
            return null;
        }
        if (values.length > 1) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return values[0];
    }
}
