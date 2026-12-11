package com.plasurf.api.feed.repository;

import com.plasurf.api.feed.entity.FeedEntry;
import com.plasurf.api.feed.entity.FeedEntry.Kind;
import com.plasurf.api.feed.entity.FeedEntry.SortKey;
import com.plasurf.api.profile.repository.VisibleProfileSql;
import java.sql.ResultSet;
import java.sql.SQLException;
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
 * 홈 피드 한 페이지의 항목(종류, ID, 활동 시각)을 정렬 순서대로 읽는다. 내용은 PostContentQuery, ReviewContentQuery가 읽는다.
 * 근거: plasurf-docs design/api/feed-and-posts.md "홈 피드 조회", "피드 정렬과 하이라이트", design/data-model.md "공개 조회·피드·지도",
 *       policies/product-policy.md "홈 피드", "콘텐츠와 프로필의 공개 범위"
 *
 * - 대상: 현재 프로필이 팔로우하는(follows 행이 있는) 프로필의 게시글과 현재 대표 리뷰. 팔로우 이전 콘텐츠도 포함한다.
 * - 열람 조건: VisibleProfileSql.postVisibleTo, reviewVisibleTo(작성자 상태, 차단, 프로필과 콘텐츠의 노출 제한, 공개 설정, 기록 공개 범위).
 *   팔로우가 전제라 프로필 공개 설정 조건은 늘 맞지만, 규칙을 한 곳에서 읽도록 같은 조각을 쓴다.
 * - 정렬: 활동 시각 내림차순, 같으면 게시글 우선(kind_order 1 > 0), 같은 종류 안에서는 id 내림차순(PostgreSQL uuid 순서).
 *   세 키를 모두 내림차순으로 맞춰 커서 조건을 행 비교 하나로 쓴다. 같은 시각의 항목이 빠지거나 겹치지 않는다.
 */
@Repository
@RequiredArgsConstructor
public class HomeFeedQuery {

    private static final String ENTRIES = "SELECT kind, id, activity_at FROM ("
            + "SELECT 'post' AS kind, " + Kind.POST.order() + " AS kind_order, p.id, p.created_at AS activity_at "
            + "FROM follows f JOIN posts p ON p.author_profile_id = f.followed_profile_id "
            + "WHERE f.follower_profile_id = :viewer AND " + VisibleProfileSql.postVisibleTo(":viewer", "p.author_profile_id", "p.id") + " "
            + "UNION ALL "
            + "SELECT 'review', " + Kind.REVIEW.order() + ", pp.review_id, pp.review_updated_at "
            + "FROM follows f JOIN profile_places pp ON pp.profile_id = f.followed_profile_id "
            + "WHERE f.follower_profile_id = :viewer AND pp.review_id IS NOT NULL AND "
            + VisibleProfileSql.reviewVisibleTo(":viewer", "pp.profile_id", "pp.visibility", "pp.review_id")
            + ") feed ";
    private static final String ORDER = "ORDER BY activity_at DESC, kind_order DESC, id DESC LIMIT :limit";
    private static final String FIRST_PAGE = ENTRIES + ORDER;
    private static final String NEXT_PAGE = ENTRIES + "WHERE (activity_at, kind_order, id) < (:afterAt, :afterOrder, :afterId) " + ORDER;

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * @param after 이전 페이지 마지막 항목의 정렬 키. 첫 페이지면 null
     * @param fetchSize 읽을 최대 건수(PageLimit.fetchSize)
     */
    public List<FeedEntry> findPage(UUID viewerProfileId, SortKey after, int fetchSize) {
        Map<String, Object> params = new HashMap<>();
        params.put("viewer", viewerProfileId);
        params.put("limit", fetchSize);
        if (after == null) {
            return jdbc.query(FIRST_PAGE, params, HomeFeedQuery::map);
        }
        params.put("afterAt", after.activityAt().atOffset(ZoneOffset.UTC));
        params.put("afterOrder", after.kindValue().order());
        params.put("afterId", after.id());
        return jdbc.query(NEXT_PAGE, params, HomeFeedQuery::map);
    }

    private static FeedEntry map(ResultSet rs, int row) throws SQLException {
        return new FeedEntry(Kind.ofCode(rs.getString("kind")), rs.getObject("id", UUID.class),
                rs.getObject("activity_at", OffsetDateTime.class).toInstant());
    }
}
