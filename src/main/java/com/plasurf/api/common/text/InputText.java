package com.plasurf.api.common.text;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.text.Normalizer;

/**
 * 회원이 쓰는 선택 텍스트(메모, 리뷰 본문 등)의 공통 처리.
 * 근거: plasurf-docs policies/product-policy.md "공통 입력 기준": 앞뒤 공백 제거(탭과 줄바꿈 포함) → NFC 정규화 → 코드 포인트 수 검사.
 * 처리 뒤 빈 선택 입력은 미입력(null)으로 저장한다. 본문 안의 공백과 줄바꿈은 보존하고 수에 넣는다.
 *
 * 저장할 수 없는 문자(널 문자 U+0000, 짝이 없는 서로게이트)는 바꾸거나 지우지 않고 400으로 거절한다. 이모지 같은 보충 평면 문자
 * (짝이 맞는 서로게이트 쌍)는 허용한다. 근거: 같은 절(docs PR 27).
 * 짝 없는 서로게이트는 정규화 전에 본다. 정규화와 UTF-8 변환이 그 값을 바꿀 수 있어, 바뀐 값을 저장하지 않으려는 것이다
 * (PR #66 5차 리뷰. 고치기 전에는 200으로 받았다).
 * 다른 제어문자 제한은 문서에 범위가 없어 넣지 않는다.
 */
public final class InputText {

    private InputText() {
    }

    /**
     * @param raw 요청 값. null이면 null
     * @param maxCodePoints 정리 뒤 허용하는 최대 코드 포인트 수
     * @return 정리한 값. 비면 null
     * @throws ApiException 400 VALIDATION_FAILED(길이 초과, NUL 포함)
     */
    public static String optional(String raw, int maxCodePoints) {
        if (raw == null) {
            return null;
        }
        if (hasLoneSurrogate(raw)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        String normalized = Normalizer.normalize(raw.strip(), Normalizer.Form.NFC);
        if (normalized.codePointCount(0, normalized.length()) > maxCodePoints || normalized.indexOf(0) >= 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return normalized.isEmpty() ? null : normalized;
    }

    /** String.codePoints는 짝이 맞는 쌍을 보충 평면 코드 포인트 하나로 합치고, 짝 없는 서로게이트는 그대로 낸다. */
    private static boolean hasLoneSurrogate(String value) {
        return value.codePoints().anyMatch(cp -> cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE);
    }
}
