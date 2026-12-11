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
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 이미 열람 조건을 통과한 게시글 ID들의 내용과 사진을 한 번에 읽는다. 열람 판정은 하지 않는다(목록 쿼리가 한다).
 * 근거: plasurf-docs design/data-model.md posts, post_photos
 */
@Repository
@RequiredArgsConstructor
public class PostContentQuery {

    private static final String POSTS = "SELECT p.id, p.place_id, p.body, p.content_version, p.created_at, p.updated_at, "
            + "a.id AS author_id, a.username, a.nickname, a.photo_media_id "
            + "FROM posts p JOIN profiles a ON a.id = p.author_profile_id WHERE p.id IN (:ids)";
    private static final String PHOTOS = "SELECT post_id, media_id FROM post_photos WHERE post_id IN (:ids) ORDER BY post_id, position";

    private final NamedParameterJdbcTemplate jdbc;

    /** @return 게시글 ID별 내용. 없는 ID는 빠진다 */
    public Map<UUID, PostContent> findByIds(Collection<UUID> postIds) {
        if (postIds.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> params = Map.of("ids", postIds);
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
