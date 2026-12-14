package com.plasurf.api.feed.repository;

import com.plasurf.api.place.entity.MapArea;
import com.plasurf.api.place.repository.PlaceMapQuery;
import com.plasurf.api.place.repository.PlaceSearchQuery;
import com.plasurf.api.profile.repository.VisibleProfileSql;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 지도 하이라이트의 종류별 후보와 정렬. 장소 ID와 종류별 값만 읽고 장소 요약은 따로 한 번에 읽는다.
 * 근거: plasurf-docs design/api/feed-and-posts.md "지도 하이라이트 조회", "피드 정렬과 하이라이트",
 *       policies/product-policy.md "NEW·OPEN·HOT과 추천", design/data-model.md places, profile_places
 *
 * 세 종류 모두 경계 안의 폐업하지 않은 장소만 본다. 열람 조건은 상한을 자르기 전에 건다. 그래서 볼 수 없는 리뷰나 저장은
 * truncated에도 영향이 없다.
 */
@Repository
@RequiredArgsConstructor
public class MapHighlightQuery {

    private static final String PLACE = PlaceMapQuery.WITHIN_AREA + " AND " + PlaceSearchQuery.OPEN_FOR_DISCOVERY;

    /**
     * 팔로우한 프로필의 볼 수 있는 리뷰를 장소마다 하나(가장 최근에 처음 쓴 것) 고른다. 노출 제한된 대표 리뷰는 빠진다.
     * 기간은 최초 작성 시각(review_created_at)만 본다. 수정해도 늘지 않는다.
     */
    private static final String NEW = "SELECT place_id, review_id, review_created_at FROM ("
            + "SELECT DISTINCT ON (pp.place_id) pp.place_id, pp.review_id, pp.review_created_at FROM profile_places pp "
            + "JOIN follows f ON f.followed_profile_id = pp.profile_id AND f.follower_profile_id = :viewer "
            + "JOIN places pl ON pl.id = pp.place_id "
            + "WHERE " + PLACE + " AND pp.review_id IS NOT NULL AND pp.review_created_at BETWEEN :since AND :now AND "
            + VisibleProfileSql.reviewVisibleTo(":viewer", "pp.profile_id", "pp.visibility", "pp.review_id")
            + " ORDER BY pp.place_id, pp.review_created_at DESC, pp.review_id DESC) latest "
            + "ORDER BY review_created_at DESC, review_id DESC LIMIT :limit";
    private static final String OPEN = "SELECT pl.id, pl.opened_on FROM places pl WHERE " + PLACE
            + " AND pl.opened_on BETWEEN :openedFrom AND :today ORDER BY pl.opened_on DESC, pl.id DESC LIMIT :limit";
    /**
     * 현재 공개 프로필의 전체 공개 저장 중 열람자가 볼 수 있는 것만 센다. 팔로우 중이어도 비공개 프로필과 친한 친구 공개는 세지 않는다.
     * visibleTo가 탈퇴 예약, 노출 제한, 차단을 뺀다. 열람자 자신의 저장도 같은 조건으로 센다(노출 제한된 프로필의 저장은 자기 것도 빠진다).
     * (profile_id, place_id)가 고유해 행 수가 곧 프로필 수다.
     */
    private static final String HOT = "SELECT pl.id, count(*) AS weekly_saves FROM places pl "
            + "JOIN profile_places s ON s.place_id = pl.id AND s.visibility = 'PUBLIC' AND s.saved_at BETWEEN :since AND :now "
            + "JOIN profiles p ON p.id = s.profile_id AND p.visibility = 'PUBLIC' "
            + "WHERE " + PLACE + " AND pl.sigungu_code IS NOT NULL AND " + VisibleProfileSql.visibleTo(":viewer", "s.profile_id")
            + " GROUP BY pl.id HAVING count(*) >= :minSaves ORDER BY weekly_saves DESC, pl.id DESC LIMIT :limit";

    private final NamedParameterJdbcTemplate jdbc;

    public List<NewReview> findNew(UUID viewerProfileId, MapArea area, Instant since, Instant now, int fetchSize) {
        Map<String, Object> params = params(area, fetchSize);
        params.put("viewer", viewerProfileId);
        putPeriod(params, since, now);
        return jdbc.query(NEW, params, (rs, row) -> new NewReview(rs.getObject("place_id", UUID.class),
                rs.getObject("review_id", UUID.class), rs.getObject("review_created_at", OffsetDateTime.class).toInstant()));
    }

    public List<Opened> findOpen(MapArea area, LocalDate openedFrom, LocalDate today, int fetchSize) {
        Map<String, Object> params = params(area, fetchSize);
        params.put("openedFrom", openedFrom);
        params.put("today", today);
        return jdbc.query(OPEN, params, (rs, row) -> new Opened(rs.getObject("id", UUID.class), rs.getObject("opened_on", LocalDate.class)));
    }

    public List<Popular> findHot(UUID viewerProfileId, MapArea area, Instant since, Instant now, int minSaves, int fetchSize) {
        Map<String, Object> params = params(area, fetchSize);
        params.put("viewer", viewerProfileId);
        params.put("minSaves", minSaves);
        putPeriod(params, since, now);
        return jdbc.query(HOT, params, (rs, row) -> new Popular(rs.getObject("id", UUID.class), rs.getLong("weekly_saves")));
    }

    private static Map<String, Object> params(MapArea area, int fetchSize) {
        Map<String, Object> params = new HashMap<>();
        params.put("south", area.south());
        params.put("west", area.west());
        params.put("north", area.north());
        params.put("east", area.east());
        params.put("limit", fetchSize);
        return params;
    }

    private static void putPeriod(Map<String, Object> params, Instant since, Instant now) {
        params.put("since", since.atOffset(ZoneOffset.UTC));
        params.put("now", now.atOffset(ZoneOffset.UTC));
    }

    public record NewReview(UUID placeId, UUID reviewId, Instant createdAt) {
    }

    public record Opened(UUID placeId, LocalDate openedOn) {
    }

    public record Popular(UUID placeId, long weeklySaves) {
    }
}
