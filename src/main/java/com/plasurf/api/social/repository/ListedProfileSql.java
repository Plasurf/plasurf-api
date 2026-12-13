package com.plasurf.api.social.repository;

import com.plasurf.api.social.entity.ListedProfile;
import com.plasurf.api.social.entity.ListedProfile.SortKey;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * 친한 친구 목록, 차단 목록, 팔로워와 팔로잉 목록이 같이 쓰는 페이지 읽기. 목록마다 정렬 열(listed_at)과 거르는 조건만 다르다.
 * 바탕 쿼리는 p(상대 프로필)와 listed_at 열을 내야 하고, WHERE로 끝나 커서 조건을 AND로 이어 붙일 수 있어야 한다.
 */
final class ListedProfileSql {

    private ListedProfileSql() {
    }

    /** 정렬: 시각 내림차순, 같으면 프로필 ID 내림차순(문서). 커서 조건도 같은 순서의 행 비교라 같은 시각의 항목이 빠지거나 겹치지 않는다. */
    static List<ListedProfile> findPage(NamedParameterJdbcTemplate jdbc, String base, String listedAtSql, UUID viewerId, SortKey after,
            int fetchSize) {
        return findPage(jdbc, base, listedAtSql, viewerId, Map.of(), after, fetchSize);
    }

    /** @param conditionParams 바탕 쿼리에 viewer 말고 더 필요한 파라미터 */
    static List<ListedProfile> findPage(NamedParameterJdbcTemplate jdbc, String base, String listedAtSql, UUID viewerId,
            Map<String, Object> conditionParams, SortKey after, int fetchSize) {
        Map<String, Object> params = new HashMap<>(conditionParams);
        params.put("viewer", viewerId);
        params.put("limit", fetchSize);
        StringBuilder sql = new StringBuilder(base);
        if (after != null) {
            sql.append(" AND (").append(listedAtSql).append(", p.id) < (:afterAt, :afterId)");
            params.put("afterAt", after.listedAt().atOffset(ZoneOffset.UTC));
            params.put("afterId", after.id());
        }
        sql.append(" ORDER BY ").append(listedAtSql).append(" DESC, p.id DESC LIMIT :limit");
        return jdbc.query(sql.toString(), params, ListedProfileSql::map);
    }

    private static ListedProfile map(ResultSet rs, int row) throws SQLException {
        return new ListedProfile(rs.getObject("id", UUID.class), rs.getString("username"), rs.getString("nickname"),
                rs.getObject("photo_media_id", UUID.class), rs.getObject("listed_at", OffsetDateTime.class).toInstant());
    }
}
