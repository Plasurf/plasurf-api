package com.plasurf.api.record.repository;

import com.plasurf.api.profile.entity.Author;
import com.plasurf.api.record.entity.ReviewContent;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 이미 열람 조건을 통과한 대표 리뷰 ID들의 내용과 사진을 읽는다. 열람 판정은 하지 않는다(목록 쿼리가 한다).
 * 메모, 방문 상태, 공개 범위는 읽지 않는다(다른 회원 응답에 없다).
 * 근거: plasurf-docs design/data-model.md profile_places, profile_place_photos
 */
@Repository
@RequiredArgsConstructor
public class ReviewContentQuery {

    private static final String REVIEWS = "SELECT pp.review_id, pp.place_id, pp.rating, pp.review, pp.review_version, "
            + "pp.review_created_at, pp.review_updated_at, a.id AS author_id, a.username, a.nickname, a.photo_media_id "
            + "FROM profile_places pp JOIN profiles a ON a.id = pp.profile_id WHERE pp.review_id IN (:ids)";
    private static final String PHOTOS = "SELECT pp.review_id, ph.media_id FROM profile_place_photos ph "
            + "JOIN profile_places pp ON pp.id = ph.profile_place_id WHERE pp.review_id IN (:ids) ORDER BY pp.review_id, ph.position";

    private static final String PHOTO_KEY = "SELECT m.storage_key FROM profile_places pp "
            + "JOIN profile_place_photos ph ON ph.profile_place_id = pp.id JOIN media m ON m.id = ph.media_id "
            + "WHERE pp.review_id = :review AND ph.media_id = :media AND m.status = 'READY'";

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 전제조건: 현재 열람자 기준의 열람 판정(VisibleProfileSql.reviewVisibleTo)을 이미 통과한 리뷰 ID만 넘긴다. 이 메서드는
     * 작성자 상태, 차단, 노출 제한, 기록 공개 범위를 보지 않으므로, 판정하지 않은 ID를 넘기면 볼 수 없는 리뷰가 응답에 들어간다.
     *
     * @param visibilityCheckedReviewIds 같은 트랜잭션에서 열람 판정을 통과한 profile_places.review_id(예: HomeFeedQuery 결과)
     * @return 리뷰 ID별 내용. 없는 ID는 빠진다
     */
    public Map<UUID, ReviewContent> findVisibilityChecked(Collection<UUID> visibilityCheckedReviewIds) {
        if (visibilityCheckedReviewIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> params = Map.of("ids", visibilityCheckedReviewIds);
        Map<UUID, List<UUID>> photos = new HashMap<>();
        jdbc.query(PHOTOS, params, rs -> {
            photos.computeIfAbsent(rs.getObject("review_id", UUID.class), id -> new ArrayList<>()).add(rs.getObject("media_id", UUID.class));
        });
        Map<UUID, ReviewContent> reviews = new HashMap<>();
        jdbc.query(REVIEWS, params, rs -> {
            ReviewContent review = map(rs, photos);
            reviews.put(review.id(), review);
        });
        return reviews;
    }

    /**
     * 전제조건은 findVisibilityChecked와 같다. 리뷰의 열람 판정을 통과한 ID만 넘긴다.
     *
     * @return 지금 이 리뷰에 붙어 있고 READY인 사진의 객체 키. 아니면 빈 값
     */
    public Optional<String> findVisibilityCheckedPhotoKey(UUID visibilityCheckedReviewId, UUID mediaId) {
        return jdbc.queryForList(PHOTO_KEY, Map.of("review", visibilityCheckedReviewId, "media", mediaId), String.class).stream().findFirst();
    }

    private static ReviewContent map(ResultSet rs, Map<UUID, List<UUID>> photos) throws SQLException {
        UUID id = rs.getObject("review_id", UUID.class);
        Author author = new Author(rs.getObject("author_id", UUID.class), rs.getString("username"), rs.getString("nickname"),
                rs.getObject("photo_media_id", UUID.class));
        return new ReviewContent(id, rs.getObject("place_id", UUID.class), author, rs.getBigDecimal("rating"), rs.getString("review"),
                rs.getLong("review_version"), instant(rs, "review_created_at"), instant(rs, "review_updated_at"),
                List.copyOf(photos.getOrDefault(id, List.of())));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }
}
