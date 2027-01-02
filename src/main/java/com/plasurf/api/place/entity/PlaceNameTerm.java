package com.plasurf.api.place.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * 장소명 검색어 정리. 장소 검색, 지도, 내 장소 기록 목록, 프로필이 저장한 장소 목록이 같은 규칙을 쓴다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소명 비교", "장소 검색", "내 장소 기록 목록 조회", policies/product-policy.md "공통 입력 기준"
 */
public final class PlaceNameTerm {

    /**
     * 커서 범위에서 검색어를 담는 조회 조건 이름. 검색어를 받는 목록이 모두 이 이름을 쓴다.
     * 주의: 예전 이름 "q"로 되돌리지 않는다. 띄어쓰기를 구분하던 때 받은 커서를 이 이름 차이로 거절한다. 공백이 없는 검색어는 정리한 값이
     * 예전과 같아, 이름까지 같으면 예전 커서가 통과한다(design/api/places-and-records.md "장소명 비교").
     */
    public static final String CURSOR_CONDITION = "nameKey";

    /** 유니코드 White_Space 문자. 장소 이름 쪽에서 DB 함수가 지우는 문자와 같아야 한다. */
    private static final Pattern WHITE_SPACE = Pattern.compile("\\p{IsWhite_Space}+");

    private PlaceNameTerm() {
    }

    /**
     * NFC → 위치에 관계없이 White_Space 문자 제거. 장소 이름도 같은 순서로 정리해 비교한다(PlaceNameSql).
     * strip()을 쓰지 않는 이유: White_Space가 아닌 U+001C~U+001F까지 지워 이름 쪽과 결과가 달라진다.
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
        String normalized = WHITE_SPACE.matcher(Normalizer.normalize(q, Normalizer.Form.NFC)).replaceAll("");
        if (normalized.indexOf(0) >= 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return normalized.isEmpty() ? null : normalized;
    }
}
