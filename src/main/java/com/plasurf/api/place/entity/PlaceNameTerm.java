package com.plasurf.api.place.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.text.Normalizer;

/**
 * 장소명 검색어 정리. 장소 검색, 지도, 내 장소 기록 목록, 프로필이 저장한 장소 목록이 같은 규칙을 쓴다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소 검색", "내 장소 기록 목록 조회", policies/product-policy.md "공통 입력 기준"
 */
public final class PlaceNameTerm {

    private PlaceNameTerm() {
    }

    /**
     * 앞뒤 공백 제거(탭, 줄바꿈 포함) → NFC.
     * 널 문자(U+0000)는 400이다. 공백 제거와 NFC를 그대로 통과하는데 PostgreSQL text 파라미터가 받지 못해 쿼리에서 500이 났다
     * ("invalid byte sequence for encoding UTF8: 0x00", PR #59 리뷰, 2026-12-11 재현). 닉네임 정리(Profile.normalizeNickname)와 같은 기준이다.
     *
     * @return 정리한 검색어. 보내지 않았거나 정리 뒤 비었으면 null
     * @throws ApiException 400 VALIDATION_FAILED: 널 문자가 있다
     */
    public static String of(String q) {
        if (q == null) {
            return null;
        }
        String normalized = Normalizer.normalize(q.strip(), Normalizer.Form.NFC);
        if (normalized.indexOf(0) >= 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return normalized.isEmpty() ? null : normalized;
    }
}
