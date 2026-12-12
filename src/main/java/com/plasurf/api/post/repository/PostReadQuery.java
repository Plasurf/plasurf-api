package com.plasurf.api.post.repository;

import com.plasurf.api.post.entity.PostSortKey;
import com.plasurf.api.post.entity.ReadablePost;
import com.plasurf.api.profile.repository.VisibleProfileSql;
import com.plasurf.api.profile.repository.VisibleProfileSql.Target;
import java.sql.ResultSet;
import java.sql.SQLException;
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
 * 현재 프로필이 읽을 수 있는 게시글을 고른다. 내용은 PostContentQuery가 읽는다.
 * 근거: plasurf-docs design/api/feed-and-posts.md "게시글 상세 조회", "장소 게시글 목록 조회"(상세와 같은 열람 조건)
 */
@Repository
@RequiredArgsConstructor
public class PostReadQuery {

    /**
     * 읽을 수 있는 글: 작성자 자신이거나(노출 제한과 관계없이) 다른 회원으로서 볼 수 있다(postVisibleTo, 홈 피드와 같은 조건).
     * 작성자를 따로 두는 이유: postVisibleTo는 다른 회원의 조건이라 제한된 자기 글과, 자기 팔로우가 없어 비공개 프로필의 자기 글도 숨긴다.
     * restricted는 작성자에게만 판정하고 다른 회원이면 NULL이다.
     */
    private static final String READABLE = "SELECT p.id, p.created_at, CASE WHEN p.author_profile_id = :viewer THEN "
            + VisibleProfileSql.restricted(Target.POST, "p.id") + " END AS restricted FROM posts p "
            + "WHERE (p.author_profile_id = :viewer OR " + VisibleProfileSql.postVisibleTo(":viewer", "p.author_profile_id", "p.id") + ")";
    private static final String BY_ID = READABLE + " AND p.id = :post";
    private static final String BY_PLACE = READABLE + " AND p.place_id = :place";

    private final NamedParameterJdbcTemplate jdbc;

    /** @return 없거나 읽을 수 없으면 빈 값(둘을 구분하지 않는다) */
    public Optional<ReadablePost> findById(UUID viewer, UUID post) {
        return jdbc.query(BY_ID, Map.of("viewer", viewer, "post", post), PostReadQuery::map).stream().findFirst();
    }

    /** 작성 시각 내림차순, 같으면 게시글 ID 내림차순(문서). 커서 조건도 같은 순서의 행 비교다. */
    public List<ReadablePost> findByPlace(UUID viewer, UUID place, PostSortKey after, int fetchSize) {
        Map<String, Object> params = new HashMap<>();
        params.put("viewer", viewer);
        params.put("place", place);
        params.put("limit", fetchSize);
        StringBuilder sql = new StringBuilder(BY_PLACE);
        if (after != null) {
            sql.append(" AND (p.created_at, p.id) < (:afterAt, :afterId)");
            params.put("afterAt", after.createdAt().atOffset(ZoneOffset.UTC));
            params.put("afterId", after.id());
        }
        sql.append(" ORDER BY p.created_at DESC, p.id DESC LIMIT :limit");
        return jdbc.query(sql.toString(), params, PostReadQuery::map);
    }

    private static ReadablePost map(ResultSet rs, int row) throws SQLException {
        return new ReadablePost(new PostSortKey(rs.getObject("created_at", OffsetDateTime.class).toInstant(), rs.getObject("id", UUID.class)),
                rs.getObject("restricted", Boolean.class));
    }
}
