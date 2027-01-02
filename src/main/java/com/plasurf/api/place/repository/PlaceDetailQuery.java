package com.plasurf.api.place.repository;

import com.plasurf.api.place.entity.PlaceCard;
import com.plasurf.api.place.entity.PlaceDetailInfo;
import com.plasurf.api.profile.repository.VisibleProfileSql;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 장소 하나의 상세 정보와 회원 기준 지인 수를 읽는다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소 상세 조회", "장소 응답 형식", design/data-model.md places, place_photos,
 *       place_category_assignments, place_labels, place_label_assignments, profile_places
 *
 * 정렬(문서에 순서가 없는 목록):
 * - categories: 장소 분류 선택지와 같은 sort_order 오름차순, 같으면 code의 코드 포인트 순서("장소 분류와 저장 아이콘 조회", PR 17).
 *   COLLATE "C"인 이유는 PlaceCategoryQuery와 같다.
 * - labels: 레이블에는 표시 순서 컬럼이 없어 code의 코드 포인트 순서로 둔다.
 * 비활성 카테고리와 레이블도 연결이 남아 있으면 보여 준다. 비활성은 새 부여만 막고 기존 연결은 유지한다(data-model place_label_assignments,
 * place_categories).
 */
@Repository
@RequiredArgsConstructor
public class PlaceDetailQuery {

    private static final String PLACE = "SELECT pl.id, pl.name, pl.description, pl.road_address, pl.lot_address, pl.detail_location, "
            + "pl.sido, pl.sigungu, pl.eupmyeondong, pl.latitude, pl.longitude, pl.business_status, "
            + "c.code AS category_code, c.name AS category_name, c.icon_code "
            + "FROM places pl "
            + "JOIN place_category_assignments pca ON pca.place_id = pl.id AND pca.is_primary "
            + "JOIN place_categories c ON c.id = pca.category_id "
            + "WHERE pl.id = :place";
    private static final String PHOTOS = "SELECT storage_key FROM place_photos WHERE place_id = :place ORDER BY position";
    private static final String CATEGORIES = "SELECT c.code, c.name, c.icon_code FROM place_category_assignments pca "
            + "JOIN place_categories c ON c.id = pca.category_id WHERE pca.place_id = :place ORDER BY c.sort_order, c.code COLLATE \"C\"";
    private static final String LABELS = "SELECT l.code, l.name FROM place_label_assignments la "
            + "JOIN place_labels l ON l.id = la.label_id WHERE la.place_id = :place ORDER BY l.code COLLATE \"C\"";
    private static final String EXISTS = "SELECT EXISTS (SELECT 1 FROM places WHERE id = :place)";

    /**
     * 지인 저장 수와 지인 리뷰 수. 각각 이 장소의 scope=following 저장 목록과 대표 리뷰 목록과 같은 열람 조건이다
     * ("장소 응답 형식" 회원 상세의 viewer). 팔로우는 성립한 것만 follows에 있다. 자기 자신은 팔로우할 수 없어 들지 않는다.
     * 저장 표시(PlaceSummaryQuery saved_by_following)와 같은 조건이라 수가 0이면 savedByFollowing도 거짓이다.
     */
    private static final String FOLLOWING_COUNTS = "SELECT "
            + "(SELECT count(*) FROM profile_places s JOIN follows f ON f.followed_profile_id = s.profile_id AND f.follower_profile_id = :viewer "
            + "WHERE s.place_id = :place AND s.saved_at IS NOT NULL AND "
            + VisibleProfileSql.recordVisibleTo(":viewer", "s.profile_id", "s.visibility") + ") AS saved_count, "
            + "(SELECT count(*) FROM profile_places r JOIN follows f ON f.followed_profile_id = r.profile_id AND f.follower_profile_id = :viewer "
            + "WHERE r.place_id = :place AND r.review_id IS NOT NULL AND "
            + VisibleProfileSql.reviewVisibleTo(":viewer", "r.profile_id", "r.visibility", "r.review_id") + ") AS review_count";

    private final NamedParameterJdbcTemplate jdbc;

    public boolean exists(UUID placeId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(EXISTS, Map.of("place", placeId), Boolean.class));
    }

    /** @return 없으면 빈 값. 폐업 장소도 돌려준다 */
    public Optional<PlaceDetailInfo> find(UUID placeId) {
        Map<String, Object> params = Map.of("place", placeId);
        List<String> photos = jdbc.queryForList(PHOTOS, params, String.class);
        List<PlaceCard.Category> categories = jdbc.query(CATEGORIES, params, (rs, row) -> category(rs, "code", "name"));
        List<PlaceDetailInfo.Label> labels = jdbc.query(LABELS, params, (rs, row) -> new PlaceDetailInfo.Label(rs.getString("code"),
                rs.getString("name")));
        return jdbc.query(PLACE, params, (rs, row) -> new PlaceDetailInfo(rs.getObject("id", UUID.class), rs.getString("name"),
                rs.getString("description"), rs.getString("road_address"), rs.getString("lot_address"), rs.getString("detail_location"),
                rs.getString("sido"), rs.getString("sigungu"), rs.getString("eupmyeondong"), rs.getDouble("latitude"), rs.getDouble("longitude"),
                category(rs, "category_code", "category_name"), rs.getString("business_status"), photos, categories, labels))
                .stream().findFirst();
    }

    public FollowingCounts followingCounts(UUID viewerProfileId, UUID placeId) {
        return jdbc.queryForObject(FOLLOWING_COUNTS, Map.of("viewer", viewerProfileId, "place", placeId),
                (rs, row) -> new FollowingCounts(rs.getLong("saved_count"), rs.getLong("review_count")));
    }

    private static PlaceCard.Category category(ResultSet rs, String code, String name) throws SQLException {
        return new PlaceCard.Category(rs.getString(code), rs.getString(name), rs.getString("icon_code"));
    }

    public record FollowingCounts(long savedProfileCount, long reviewCount) {
    }
}
