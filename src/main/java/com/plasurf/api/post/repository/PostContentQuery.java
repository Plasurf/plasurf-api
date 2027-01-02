package com.plasurf.api.post.repository;

import com.plasurf.api.post.entity.PostContent;
import com.plasurf.api.profile.entity.Author;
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
 * 이미 열람 조건을 통과한 게시글 ID들의 내용과 사진을 읽는다. 열람 판정은 하지 않는다(목록 쿼리가 한다).
 * 근거: plasurf-docs design/data-model.md posts, post_photos
 */
@Repository
@RequiredArgsConstructor
public class PostContentQuery {

    private static final String POSTS = "SELECT p.id, p.place_id, p.body, p.content_version, p.created_at, p.updated_at, "
            + "a.id AS author_id, a.username, a.nickname, a.photo_media_id "
            + "FROM posts p JOIN profiles a ON a.id = p.author_profile_id WHERE p.id IN (:ids)";
    private static final String PHOTOS = "SELECT post_id, media_id FROM post_photos WHERE post_id IN (:ids) ORDER BY post_id, position";

    private static final String PHOTO_KEY = "SELECT m.storage_key FROM post_photos ph JOIN media m ON m.id = ph.media_id "
            + "WHERE ph.post_id = :post AND ph.media_id = :media AND m.status = 'READY'";

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 전제조건: 현재 열람자 기준의 열람 판정(VisibleProfileSql.postVisibleTo, 또는 작성자 자신)을 이미 통과한 게시글 ID만 넘긴다. 이 메서드는
     * 작성자 상태, 차단, 노출 제한, 공개 설정을 보지 않으므로, 판정하지 않은 ID를 넘기면 볼 수 없는 글이 응답에 들어간다.
     *
     * @param visibilityCheckedPostIds 같은 트랜잭션에서 열람 판정을 통과한 게시글 ID(예: HomeFeedQuery, PostReadQuery 결과)
     * @return 게시글 ID별 내용. 없는 ID는 빠진다
     */
    public Map<UUID, PostContent> findVisibilityChecked(Collection<UUID> visibilityCheckedPostIds) {
        if (visibilityCheckedPostIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> params = Map.of("ids", visibilityCheckedPostIds);
        Map<UUID, List<UUID>> photos = new HashMap<>();
        jdbc.query(PHOTOS, params, rs -> {
            photos.computeIfAbsent(rs.getObject("post_id", UUID.class), id -> new ArrayList<>()).add(rs.getObject("media_id", UUID.class));
        });
        Map<UUID, PostContent> posts = new HashMap<>();
        jdbc.query(POSTS, params, rs -> {
            PostContent post = map(rs, photos);
            posts.put(post.id(), post);
        });
        return posts;
    }

    /**
     * 전제조건은 findVisibilityChecked와 같다. 게시글의 열람 판정을 통과한 ID만 넘긴다.
     *
     * @return 지금 이 게시글에 붙어 있고 READY인 사진의 객체 키. 아니면 빈 값
     */
    public Optional<String> findVisibilityCheckedPhotoKey(UUID visibilityCheckedPostId, UUID mediaId) {
        return jdbc.queryForList(PHOTO_KEY, Map.of("post", visibilityCheckedPostId, "media", mediaId), String.class).stream().findFirst();
    }

    private static PostContent map(ResultSet rs, Map<UUID, List<UUID>> photos) throws SQLException {
        UUID id = rs.getObject("id", UUID.class);
        Author author = new Author(rs.getObject("author_id", UUID.class), rs.getString("username"), rs.getString("nickname"),
                rs.getObject("photo_media_id", UUID.class));
        return new PostContent(id, rs.getObject("place_id", UUID.class), author, rs.getString("body"), rs.getLong("content_version"),
                instant(rs, "created_at"), instant(rs, "updated_at"), List.copyOf(photos.getOrDefault(id, List.of())));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }
}
