package com.plasurf.api.place.repository;

import com.plasurf.api.place.entity.PlaceCard;
import com.plasurf.api.profile.repository.VisibleProfileSql;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 여러 장소의 요약을 현재 프로필 기준으로 한 번에 읽는다(목록 카드마다 따로 부르지 않는다).
 * 근거: plasurf-docs design/api/places-and-records.md "장소 응답 형식", policies/product-policy.md "저장 수와 관계 수", "지도",
 *       design/data-model.md places, place_photos, place_category_assignments, profile_places, "공개 조회·피드·지도"
 *
 * - 대표 카테고리: is_primary인 연결. 장소마다 정확히 하나라는 것은 관리자 쓰기가 보장한다(data-model place_category_assignments).
 * - 사진: 순번이 가장 앞선 공용 사진(순번 1이 대표, data-lifecycle "공용 장소 사진").
 * - savedByMe, visitStatus: 현재 프로필의 기록만 본다. 공개 범위와 관계없다.
 * - savedByFollowing: 현재 프로필이 팔로우하고 볼 수 있는 저장이 하나라도 있으면 참.
 * - savedProfileCount: 볼 수 있는 저장의 프로필 수. 현재 프로필 자신의 저장은 공개 범위와 노출 제한에 관계없이 센다
 *   (plasurf-docs PR #13 "저장 수와 관계 수"). (profile_id, place_id)가 고유라 행 수가 곧 프로필 수다.
 */
@Repository
@RequiredArgsConstructor
public class PlaceSummaryQuery {

    /**
     * 현재 프로필이 팔로우하고 볼 수 있는 저장이 있다. 바깥 쿼리의 places 별칭은 pl, 파라미터는 :viewer다.
     * 지도의 scope=following도 이 조각으로 고른다. 그래서 그 결과의 savedByFollowing은 언제나 참이다.
     */
    static final String SAVED_BY_FOLLOWING = "EXISTS (SELECT 1 FROM profile_places s "
            + "JOIN follows sf ON sf.followed_profile_id = s.profile_id AND sf.follower_profile_id = :viewer "
            + "WHERE s.place_id = pl.id AND s.saved_at IS NOT NULL AND "
            + VisibleProfileSql.recordVisibleTo(":viewer", "s.profile_id", "s.visibility") + ")";

    private static final String PLACE_COLUMNS = "SELECT pl.id, pl.name, pl.road_address, pl.lot_address, pl.sido, pl.sigungu, "
            + "pl.eupmyeondong, pl.latitude, pl.longitude, pl.business_status, c.code AS category_code, c.name AS category_name, "
            + "c.icon_code, (SELECT ph.storage_key FROM place_photos ph WHERE ph.place_id = pl.id ORDER BY ph.position LIMIT 1) AS photo_key, ";
    private static final String PRIMARY_CATEGORY = "FROM places pl "
            + "JOIN place_category_assignments pca ON pca.place_id = pl.id AND pca.is_primary "
            + "JOIN place_categories c ON c.id = pca.category_id ";
    private static final String SQL = PLACE_COLUMNS
            + "mine.saved_at IS NOT NULL AS saved_by_me, mine.status AS my_status, "
            + SAVED_BY_FOLLOWING + " AS saved_by_following, "
            + "(SELECT count(*) FROM profile_places s WHERE s.place_id = pl.id AND s.saved_at IS NOT NULL "
            + "AND (s.profile_id = :viewer OR " + VisibleProfileSql.recordVisibleTo(":viewer", "s.profile_id", "s.visibility") + ")) "
            + "AS saved_profile_count "
            + PRIMARY_CATEGORY
            + "LEFT JOIN profile_places mine ON mine.place_id = pl.id AND mine.profile_id = :viewer "
            + "WHERE pl.id IN (:ids)";
    /** 비회원용. 회원 정보(저장, 팔로우)는 읽지 않고 그 열은 빈 값으로 채운다. */
    private static final String PUBLIC_SQL = PLACE_COLUMNS
            + "false AS saved_by_me, NULL::text AS my_status, false AS saved_by_following, 0 AS saved_profile_count "
            + PRIMARY_CATEGORY
            + "WHERE pl.id IN (:ids)";

    private final NamedParameterJdbcTemplate jdbc;

    /** @return 찾은 장소만 담는다. 없는 ID는 빠진다 */
    public List<PlaceCard> findForViewer(UUID viewerProfileId, Collection<UUID> placeIds) {
        if (placeIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query(SQL, Map.of("viewer", viewerProfileId, "ids", placeIds), PlaceSummaryQuery::map);
    }

    /** 비회원 목록용 공용 정보. 회원 표시 값은 채우지 않으므로 응답의 viewer는 null로 만든다(PlaceSummary.publicOf). */
    public List<PlaceCard> findPublic(Collection<UUID> placeIds) {
        if (placeIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query(PUBLIC_SQL, Map.of("ids", placeIds), PlaceSummaryQuery::map);
    }

    private static PlaceCard map(ResultSet rs, int row) throws SQLException {
        return new PlaceCard(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("road_address"), rs.getString("lot_address"),
                rs.getString("sido"), rs.getString("sigungu"), rs.getString("eupmyeondong"), rs.getDouble("latitude"), rs.getDouble("longitude"),
                new PlaceCard.Category(rs.getString("category_code"), rs.getString("category_name"), rs.getString("icon_code")),
                rs.getString("business_status"), rs.getString("photo_key"), rs.getBoolean("saved_by_me"), rs.getBoolean("saved_by_following"),
                rs.getLong("saved_profile_count"), rs.getString("my_status"));
    }
}
