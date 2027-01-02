package com.plasurf.api.place.repository;

import com.plasurf.api.place.entity.PlaceSearchFilter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 장소 검색의 조건과 정렬. 장소 ID와 정렬 키만 읽고 요약은 PlaceSummaryQuery가 ID 목록으로 읽는다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소 검색", "장소 응답 형식"
 *
 * - 폐업은 빼고 휴업은 넣는다. 카테고리는 대표가 아니어도 찾는다.
 * - 정렬: 묶음(이름이 검색어와 같음 0, 검색어로 시작 1, 나머지 2) → 저장된 이름의 코드 포인트 순서 → 장소 ID. 검색어가 없으면 묶음은 모두 0이다.
 * - 묶음 판정도 부분 일치와 같이 공백을 지운 이름을 ILIKE로 비교해서 띄어쓰기와 대소문자를 같은 규칙으로 무시한다.
 * - 정렬과 커서 비교에 COLLATE "C"를 쓰는 이유: 문서가 코드 포인트 순서를 정했고 DB 기본 정렬 규칙은 이와 다르다. 둘이 다르면 페이지에서
 *   빠지거나 겹친다.
 */
@Repository
@RequiredArgsConstructor
public class PlaceSearchQuery {

    private static final String NAME_GROUP = "CASE WHEN name_key ILIKE :name ESCAPE '\\' THEN 0 "
            + "WHEN name_key ILIKE :name || '%' ESCAPE '\\' THEN 1 ELSE 2 END";
    /** 카테고리 조건. 지도와 같이 쓴다. 바깥 쿼리의 places 별칭은 pl, 파라미터는 :category다. */
    static final String HAS_CATEGORY = "EXISTS (SELECT 1 FROM place_category_assignments ca JOIN place_categories cc ON cc.id = ca.category_id "
            + "WHERE ca.place_id = pl.id AND cc.code = :category)";
    public static final String OPEN_FOR_DISCOVERY = "pl.business_status <> 'CLOSED'";

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * @param filter 조건이 하나 이상이고 matchesNothing()이 거짓이다
     * @param after 이전 페이지 마지막 항목의 정렬 키. 첫 페이지면 null
     */
    public List<Row> findPage(PlaceSearchFilter filter, SortKey after, int fetchSize) {
        Map<String, Object> params = new HashMap<>();
        params.put("limit", fetchSize);
        StringBuilder sql = new StringBuilder("SELECT id, name, name_group FROM (" + found(params, filter) + ") found");
        if (after != null) {
            sql.append(" WHERE (name_group, name COLLATE \"C\", id) > (:afterGroup, :afterName, :afterId)");
            params.put("afterGroup", after.group());
            params.put("afterName", after.name());
            params.put("afterId", after.id());
        }
        sql.append(" ORDER BY name_group, name COLLATE \"C\", id LIMIT :limit");
        return jdbc.query(sql.toString(), params, (rs, row) -> new Row(rs.getObject("id", UUID.class),
                new SortKey(rs.getInt("name_group"), rs.getString("name"), rs.getObject("id", UUID.class))));
    }

    /**
     * 조건에 맞는 장소의 id, name, name_group.
     *
     * 검색어가 있으면 공백을 지운 이름(name_key)을 안쪽 쿼리에서 한 번 계산하고 바깥에서 부분 일치와 묶음을 판정한다.
     * 주의: 안쪽의 OFFSET 0을 지우지 않는다. 지우면 PostgreSQL이 안쪽 쿼리를 바깥과 합쳐 name_key를 쓰는 곳마다 함수를 다시 부른다
     * (장소 10만, 30%가 맞는 검색어: 한 번 계산 125ms, 세 번 계산 279ms, 2027-01-02, #181).
     */
    private static String found(Map<String, Object> params, PlaceSearchFilter filter) {
        StringBuilder where = new StringBuilder(OPEN_FOR_DISCOVERY);
        appendCategory(where, params, filter);
        if (filter.name() == null) {
            return "SELECT pl.id, pl.name, 0 AS name_group FROM places pl WHERE " + where;
        }
        where.append(" AND ").append(PlaceNameSql.NAME_GRAMS_MATCH);
        putName(params, filter.name());
        return "SELECT id, name, " + NAME_GROUP + " AS name_group FROM (SELECT pl.id, pl.name, " + PlaceNameSql.NAME_KEY
                + " AS name_key FROM places pl WHERE " + where + " OFFSET 0) keyed WHERE " + PlaceNameSql.NAME_KEY_COLUMN_MATCHES;
    }

    /** 이름과 카테고리 조건을 " AND ..."로 잇고 파라미터를 넣는다. 지도가 검색과 같은 조건으로 좁힐 때 쓴다. */
    static void appendConditions(StringBuilder where, Map<String, Object> params, PlaceSearchFilter filter) {
        if (filter.name() != null) {
            where.append(" AND ").append(PlaceNameSql.NAME_GRAMS_MATCH).append(" AND ").append(PlaceNameSql.NAME_MATCHES);
            putName(params, filter.name());
        }
        appendCategory(where, params, filter);
    }

    /** NAME_GRAMS_MATCH의 :nameText와 부분 일치의 :name */
    private static void putName(Map<String, Object> params, String name) {
        params.put("nameText", name);
        params.put("name", PlaceNameSql.escapeLike(name));
    }

    private static void appendCategory(StringBuilder where, Map<String, Object> params, PlaceSearchFilter filter) {
        if (filter.categoryCode() != null) {
            where.append(" AND ").append(HAS_CATEGORY);
            params.put("category", filter.categoryCode());
        }
    }

    public record Row(UUID id, SortKey sortKey) {
    }

    /**
     * 커서에 담는 정렬 키. 이름의 널 문자는 DB가 받지 못하므로 손댄 커서로 보고 거절한다(INVALID_CURSOR).
     */
    public record SortKey(int group, String name, UUID id) {

        public SortKey {
            if (name != null && name.indexOf(0) >= 0) {
                throw new IllegalArgumentException("커서 정렬 키의 이름이 잘못됐다");
            }
        }
    }
}
