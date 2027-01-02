package com.plasurf.api.place.repository;

import com.plasurf.api.place.entity.MapArea;
import com.plasurf.api.place.entity.MapScope;
import com.plasurf.api.place.entity.PlaceSearchFilter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 지도 영역 안의 장소 ID를 중심에서 가까운 순으로 읽는다.
 * 근거: plasurf-docs design/api/places-and-records.md "지도 안의 장소 조회", "장소 응답 형식"
 *
 * - 경계 위의 장소도 넣는다. 이름, 카테고리 조건은 검색과 같다(PlaceSearchQuery).
 * - 일반 탐색은 폐업을 뺀다. 지인 범위는 저장 표시와 같은 조건(PlaceSummaryQuery.SAVED_BY_FOLLOWING)으로 고르고 폐업도 넣는다.
 *   볼 수 없는 저장은 여기서 빠지므로 상한과 truncated에도 영향이 없다.
 * - 거리: 경도 간격에 중심 위도의 cos을 곱한 평면 거리의 제곱(순서만 쓰므로 제곱근은 구하지 않는다). 같으면 장소 ID 오름차순이다.
 */
@Repository
@RequiredArgsConstructor
public class PlaceMapQuery {

    /** 경계 위를 포함한 지도 영역 조건. 지도 하이라이트도 같이 쓴다. places 별칭은 pl, 파라미터는 :south, :west, :north, :east다. */
    public static final String WITHIN_AREA = "pl.latitude BETWEEN :south AND :north AND pl.longitude BETWEEN :west AND :east";
    private static final String IN_AREA = "SELECT pl.id FROM places pl WHERE " + WITHIN_AREA;
    private static final String NEAREST_FIRST = " ORDER BY power(pl.latitude - :centerLatitude, 2) "
            + "+ power((pl.longitude - :centerLongitude) * cos(radians(:centerLatitude)), 2), pl.id LIMIT :limit";

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * @param viewerProfileId 지인 범위에서만 쓴다. 일반 탐색이면 null이어도 된다
     * @param filter matchesNothing()이 거짓이다
     * @param fetchSize 읽을 최대 건수
     */
    public List<UUID> findIds(UUID viewerProfileId, MapArea area, MapScope scope, PlaceSearchFilter filter, int fetchSize) {
        Map<String, Object> params = new HashMap<>();
        params.put("south", area.south());
        params.put("west", area.west());
        params.put("north", area.north());
        params.put("east", area.east());
        params.put("centerLatitude", area.centerLatitude());
        params.put("centerLongitude", area.centerLongitude());
        params.put("limit", fetchSize);
        StringBuilder sql = new StringBuilder(IN_AREA);
        if (scope == MapScope.FOLLOWING) {
            sql.append(" AND ").append(PlaceSummaryQuery.SAVED_BY_FOLLOWING);
            params.put("viewer", viewerProfileId);
        } else {
            sql.append(" AND ").append(PlaceSearchQuery.OPEN_FOR_DISCOVERY);
        }
        PlaceSearchQuery.appendConditions(sql, params, filter);
        sql.append(NEAREST_FIRST);
        return jdbc.queryForList(sql.toString(), params, UUID.class);
    }
}
