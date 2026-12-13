package com.plasurf.api.profile.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.text.Normalizer;

/**
 * 프로필 검색어. 사용자명 앞부분 일치에 쓰는 정리한 값을 갖는다.
 * 근거: plasurf-docs design/api/profiles.md "프로필 검색", policies/product-policy.md "공통 입력 기준"
 *
 * @param username 앞뒤 공백을 지우고 영문 대문자를 소문자로 바꾼 값. 사용자명에 없는 글자가 남아 있을 수 있다
 */
public record UsernameQuery(Username username) {

    /**
     * 길이는 앞뒤 공백 제거 → NFC → 코드 포인트 수로 센다. 찾는 값에는 NFC를 적용하지 않는다: 켈빈 기호(U+212A)가 K가 되어
     * 영문이 아닌 입력이 일치한다(Username.normalize와 같은 이유).
     *
     * @param q 쿼리 원문. 보내지 않았으면 null(필수 쿼리)
     * @throws ApiException 400 VALIDATION_FAILED: 없거나, 정리한 값이 비었거나 사용자명 최대 길이를 넘는다
     */
    public static UsernameQuery parse(String q) {
        if (q == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        String stripped = q.strip();
        String counted = Normalizer.normalize(stripped, Normalizer.Form.NFC);
        if (counted.isEmpty() || counted.codePointCount(0, counted.length()) > Username.MAX_LENGTH) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return new UsernameQuery(Username.normalize(stripped));
    }

    public boolean canMatch() {
        return username.canStartUsername();
    }

    public String value() {
        return username.value();
    }

    /** 커서에 담는 정렬 키. 사용자명은 고유해 이 값 하나로 순서가 정해진다. */
    public record SortKey(String username) {

        /** 커서는 조작할 수 있어 저장된 사용자명일 수 없는 값을 거절한다(400 INVALID_CURSOR). */
        public SortKey {
            if (username != null && !new Username(username).canStartUsername()) {
                throw new IllegalArgumentException("커서의 사용자명 형식이 아니다");
            }
        }
    }
}
