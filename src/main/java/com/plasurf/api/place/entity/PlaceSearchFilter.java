package com.plasurf.api.place.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.HashMap;
import java.util.Map;

/**
 * 장소 검색과 지도의 이름, 카테고리 조건. 둘 다 없을 수 있고, 검색에서 하나가 필수인 것은 requireAny로 확인한다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소 검색", "지도 안의 장소 조회"
 *
 * @param name 정리한 검색어(PlaceNameTerm). 없으면 조건 없음
 * @param categoryCode 보낸 그대로의 카테고리 코드. 없으면 조건 없음. 없는 코드(빈 값 포함)는 빈 결과다
 */
public record PlaceSearchFilter(String name, String categoryCode) {

    /** @throws ApiException 400 VALIDATION_FAILED: 검색어에 널 문자가 있다 */
    public static PlaceSearchFilter parse(String q, String categoryCode) {
        return new PlaceSearchFilter(PlaceNameTerm.of(q), categoryCode);
    }

    /** @throws ApiException 400 VALIDATION_FAILED: 검색어와 카테고리가 모두 없다 */
    public PlaceSearchFilter requireAny() {
        if (name == null && categoryCode == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return this;
    }

    /**
     * 어떤 장소도 가질 수 없는 코드다. 널 문자가 든 값은 PostgreSQL text 파라미터가 받지 못해 500이 나므로 DB에 넘기지 않는다
     * (없는 카테고리 코드는 빈 목록).
     */
    public boolean matchesNothing() {
        return categoryCode != null && categoryCode.indexOf(0) >= 0;
    }

    /** 커서 범위에 넣는 조회 조건(CursorScope.conditions). 없는 조건은 넣지 않는다. */
    public Map<String, String> cursorConditions() {
        Map<String, String> conditions = new HashMap<>();
        if (name != null) {
            conditions.put(PlaceNameTerm.CURSOR_CONDITION, name);
        }
        if (categoryCode != null) {
            conditions.put("categoryCode", categoryCode);
        }
        return conditions;
    }
}
