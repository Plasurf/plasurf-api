package com.plasurf.api.feed.repository;

import com.plasurf.api.place.repository.PlaceSearchQuery;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 추천 장소 후보와 정렬. 장소 ID와 저장 수만 읽고 장소 요약은 PlaceSummaryQuery가 ID 목록으로 읽는다.
 * 근거: plasurf-docs design/api/feed-and-posts.md "추천 장소 조회"
 *
 * - 저장 수: PublicSaveSql이 세는 저장, 기간 제한 없음. (profile_id, place_id)가 고유해 행 수가 곧 프로필 수다.
 * - 제외: 폐업, 열람자가 저장한 장소(공개 범위와 관계없이). 방문이나 리뷰만 남긴 곳은 남는다.
 * - 정렬: 저장 수 내림차순, 같으면 장소 ID 내림차순. 두 키를 모두 내림차순으로 맞춰 커서 조건을 행 비교 하나로 쓴다.
 *
 * 주의: 저장 수는 조회할 때마다 다시 센다. 페이지 사이에 저장이 바뀌면 순위가 움직여 이미 본 장소가 다시 나오거나 건너뛰어질 수 있다.
 *       순위를 고정하려면 스냅샷이 필요한데 문서에 그런 요구가 없고, 추천 목록이라 이 정도 흔들림은 받아들인다.
 */
@Repository
@RequiredArgsConstructor
public class PlaceRecommendationQuery {

    private static final String CANDIDATES = "SELECT c.id, c.saves FROM ("
            + "SELECT pl.id, count(*) AS saves FROM places pl "
            + "JOIN profile_places s ON s.place_id = pl.id AND s.saved_at IS NOT NULL "
            + "JOIN profiles p ON p.id = s.profile_id "
            + "WHERE " + PlaceSearchQuery.OPEN_FOR_DISCOVERY + " AND " + PublicSaveSql.countableBy(":viewer")
            + " GROUP BY pl.id HAVING count(*) >= :minSaves) c "
            + "WHERE NOT EXISTS (SELECT 1 FROM profile_places mine WHERE mine.place_id = c.id AND mine.profile_id = :viewer "
            + "AND mine.saved_at IS NOT NULL) ";
    private static final String ORDER = "ORDER BY c.saves DESC, c.id DESC LIMIT :limit";
    private static final String FIRST_PAGE = CANDIDATES + ORDER;
    private static final String NEXT_PAGE = CANDIDATES + "AND (c.saves, c.id) < (:afterSaves, :afterId) " + ORDER;

    private final NamedParameterJdbcTemplate jdbc;

    /** @param after 이전 페이지 마지막 장소의 정렬 키. 첫 페이지면 null */
    public List<SortKey> findPage(UUID viewerProfileId, SortKey after, int minSaves, int fetchSize) {
        Map<String, Object> params = new HashMap<>();
        params.put("viewer", viewerProfileId);
        params.put("minSaves", minSaves);
        params.put("limit", fetchSize);
        if (after != null) {
            params.put("afterSaves", after.saves());
            params.put("afterId", after.id());
        }
        return jdbc.query(after == null ? FIRST_PAGE : NEXT_PAGE, params,
                (rs, row) -> new SortKey(Math.toIntExact(rs.getLong("saves")), rs.getObject("id", UUID.class)));
    }

    /**
     * 후보 하나의 정렬 키이자 커서에 담는 값.
     * saves가 long이 아니라 int인 이유와 id null을 생성자가 직접 거절하는 이유는 MutualFollowCandidate.SortKey와 같다
     * (long이면 정상 커서가 400이 되고, null이면 행 비교가 NULL이 되어 빈 페이지가 200으로 나간다).
     */
    public record SortKey(int saves, UUID id) {

        public SortKey {
            if (id == null) {
                throw new IllegalArgumentException("정렬 키의 장소 ID가 없다");
            }
            if (saves < 1) {
                throw new IllegalArgumentException("저장 수는 1 이상이다");
            }
        }
    }
}
