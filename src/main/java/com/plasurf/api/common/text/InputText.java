package com.plasurf.api.common.text;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.text.Normalizer;

/**
 * 회원이 쓰는 선택 텍스트(메모, 리뷰 본문 등)의 공통 처리.
 * 근거: plasurf-docs policies/product-policy.md "공통 입력 기준": 앞뒤 공백 제거(탭과 줄바꿈 포함) → NFC 정규화 → 코드 포인트 수 검사.
 * 처리 뒤 빈 선택 입력은 미입력(null)으로 저장한다. 본문 안의 공백과 줄바꿈은 보존하고 수에 넣는다.
 *
 * NUL(U+0000)을 거절하는 이유: PostgreSQL text는 NUL을 저장하지 못해 그대로 두면 500이 된다(Profile 닉네임과 같은 판단, PR #29 리뷰).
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
        String normalized = Normalizer.normalize(raw.strip(), Normalizer.Form.NFC);
        if (normalized.codePointCount(0, normalized.length()) > maxCodePoints || normalized.indexOf('\u0000') >= 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return normalized.isEmpty() ? null : normalized;
    }
}
