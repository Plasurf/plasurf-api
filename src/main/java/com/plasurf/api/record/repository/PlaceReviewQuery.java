package com.plasurf.api.record.repository;

import com.plasurf.api.profile.repository.VisibleProfileSql;
import com.plasurf.api.record.entity.ReviewSortKey;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 현재 프로필이 읽을 수 있는 대표 리뷰를 고른다. 내용은 ReviewContentQuery가 읽는다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소의 대표 리뷰 목록 조회", "리뷰 ID로 대표 리뷰 조회",
 *       design/api/feed-and-posts.md "지인 리뷰 피드 조회"
 */
@Repository
@RequiredArgsConstructor
public class PlaceReviewQuery {

    /**
     * 읽을 수 있는 리뷰: 작성자 자신이거나(노출 제한, 공개 범위와 관계없이) 다른 회원으로서 리뷰를 볼 수 있다(reviewVisibleTo:
     * 공개 범위, 숨긴 작성자, 차단, 노출 제한). 작성자 지정 조회와 리뷰 ID 조회가 같은 조건을 쓴다.
     */
    private static final String READABLE = "(r.profile_id = :viewer OR "
            + VisibleProfileSql.reviewVisibleTo(":viewer", "r.profile_id", "r.visibility", "r.review_id") + ")";
    /**
     * 지인 리뷰는 장소 상세의 followingReviewCount와 같은 조건이다(PlaceDetailQuery). 지인 리뷰 피드는 장소만 가리지 않고 조건이 같아
     * (feed-and-posts.md "지인 리뷰 피드 조회") 장소 조건을 뺀 이 조각을 두 목록이 같이 쓴다.
     */
    private static final String FOLLOWING = "SELECT r.review_id, r.review_updated_at FROM profile_places r "
            + "JOIN follows f ON f.followed_profile_id = r.profile_id AND f.follower_profile_id = :viewer "
            + "WHERE r.review_id IS NOT NULL AND "
            + VisibleProfileSql.reviewVisibleTo(":viewer", "r.profile_id", "r.visibility", "r.review_id");
    private static final String BY_AUTHOR = "SELECT r.review_id FROM profile_places r "
            + "WHERE r.place_id = :place AND r.profile_id = :author AND r.review_id IS NOT NULL AND " + READABLE;
    private static final String BY_ID = "SELECT r.review_id FROM profile_places r WHERE r.review_id = :review AND " + READABLE;

    private final NamedParameterJdbcTemplate jdbc;

    /** 장소 하나의 지인 리뷰 */
    public List<ReviewSortKey> findFollowing(UUID viewer, UUID place, ReviewSortKey after, int fetchSize) {
        return followingPage(FOLLOWING + " AND r.place_id = :place", new HashMap<>(Map.of("viewer", viewer, "place", place)), after, fetchSize);
    }

    /** 장소를 가리지 않은 지인 리뷰(지인 리뷰 피드) */
    public List<ReviewSortKey> findFollowingInAllPlaces(UUID viewer, ReviewSortKey after, int fetchSize) {
        return followingPage(FOLLOWING, new HashMap<>(Map.of("viewer", viewer)), after, fetchSize);
    }

    /** 마지막 내용 변경 시각 내림차순, 같으면 리뷰 ID 내림차순(두 문서가 같다). */
    private List<ReviewSortKey> followingPage(String select, Map<String, Object> params, ReviewSortKey after, int fetchSize) {
        params.put("limit", fetchSize);
        StringBuilder sql = new StringBuilder(select);
        if (after != null) {
            sql.append(" AND (r.review_updated_at, r.review_id) < (:afterAt, :afterId)");
            params.put("afterAt", after.updatedAt().atOffset(ZoneOffset.UTC));
            params.put("afterId", after.id());
        }
        sql.append(" ORDER BY r.review_updated_at DESC, r.review_id DESC LIMIT :limit");
        return jdbc.query(sql.toString(), params, (rs, row) -> new ReviewSortKey(
                rs.getObject("review_updated_at", OffsetDateTime.class).toInstant(), rs.getObject("review_id", UUID.class)));
    }

    /** 기록은 (프로필, 장소)마다 하나라 많아야 한 건이다(data-model profile_places 고유 제약). */
    public Optional<UUID> findByAuthor(UUID viewer, UUID place, UUID author) {
        return jdbc.queryForList(BY_AUTHOR, Map.of("viewer", viewer, "place", place, "author", author), UUID.class).stream().findFirst();
    }

    /** 삭제한 리뷰의 ID는 어느 행에도 남지 않아 없다(같은 장소에 다시 쓰면 새 ID다). */
    public Optional<UUID> findById(UUID viewer, UUID review) {
        return jdbc.queryForList(BY_ID, Map.of("viewer", viewer, "review", review), UUID.class).stream().findFirst();
    }
}
