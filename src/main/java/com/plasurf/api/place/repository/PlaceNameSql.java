package com.plasurf.api.place.repository;

/**
 * 장소 이름 검색의 SQL 조각. 장소 검색, 지도, 내 장소 기록 목록, 프로필이 저장한 장소 목록이 같은 규칙을 쓴다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소명 비교", "장소 검색", "내 장소 기록 목록 조회"
 */
public final class PlaceNameSql {

    /**
     * 비교에 쓰는 장소 이름. DB 함수가 NFC로 정규화하고 White_Space 문자를 모두 지운다. 검색어는 PlaceNameTerm이 같은 규칙으로 정리해 오므로
     * 함수를 다시 씌우지 않는다. 바깥 쿼리의 places 별칭은 pl이다.
     * 자바에서 식을 다시 적지 않고 함수를 부르는 이유: 인덱스 식과 조회 식이 다르면 인덱스를 쓰지 않는다.
     */
    static final String NAME_KEY = "place_search_name(pl.name)";

    /** 파라미터 :name에는 escapeLike한 값을 넣는다. ESCAPE를 적는 이유: 설정과 관계없이 escapeLike와 짝이 맞는 것을 드러낸다. */
    private static final String CONTAINS_NAME = " ILIKE '%' || :name || '%' ESCAPE '\\'";

    /** 장소명 부분 일치, 대소문자 무시, 띄어쓰기 무시. */
    public static final String NAME_MATCHES = NAME_KEY + CONTAINS_NAME;

    /** NAME_KEY를 안쪽 쿼리에서 name_key 열로 이미 계산한 곳에서 쓴다. NAME_MATCHES와 같은 비교다. */
    static final String NAME_KEY_COLUMN_MATCHES = "name_key" + CONTAINS_NAME;

    /**
     * 이름 조각 인덱스로 후보를 좁힌다. 맞는지는 NAME_MATCHES가 정하므로 함께 쓴다.
     * 파라미터 :nameText에는 escapeLike하지 않은 검색어를 넣는다. 조각은 글자 그대로 비교해서, escape한 값을 넣으면 %, _, 역슬래시가 든 검색이 빈 결과가 된다.
     * 식은 plasurf-infra 마이그레이션의 인덱스 식(name_grams(place_search_name(name)))과 같아야 한다. 다르면 인덱스를 쓰지 않는다.
     */
    static final String NAME_GRAMS_MATCH = "name_grams(" + NAME_KEY + ") @> name_grams(:nameText)";

    private PlaceNameSql() {
    }

    /** LIKE 패턴의 특수문자(%, _)와 이스케이프 문자(\)를 글자로 찾게 앞에 역슬래시를 붙인다. 역슬래시를 먼저 바꿔야 두 번 붙지 않는다. */
    public static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
