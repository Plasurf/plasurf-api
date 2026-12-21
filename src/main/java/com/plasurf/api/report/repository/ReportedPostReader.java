package com.plasurf.api.report.repository;

import com.plasurf.api.post.repository.PostReadQuery;
import com.plasurf.api.report.entity.ReportTargetType;
import com.plasurf.api.report.entity.ReportedContent;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
class ReportedPostReader implements ReportTargetReader {

    private static final String OWNER = "SELECT author_profile_id FROM posts WHERE id = ?";
    private static final String LOCK = "SELECT content_version, place_id, body FROM posts WHERE id = ? FOR SHARE";
    private static final String HAS_PHOTOS = "SELECT EXISTS (SELECT 1 FROM post_photos WHERE post_id = ?)";

    private final PostReadQuery postReadQuery;
    private final JdbcTemplate jdbc;

    @Override
    public ReportTargetType type() {
        return ReportTargetType.POST;
    }

    /** 게시글 상세 조회와 같다. */
    @Override
    public boolean isVisible(UUID viewerId, UUID targetId) {
        return postReadQuery.findById(viewerId, targetId).isPresent();
    }

    @Override
    public Optional<UUID> findOwnerProfile(UUID targetId) {
        return jdbc.queryForList(OWNER, UUID.class, targetId).stream().findFirst();
    }

    @Override
    public Optional<ReportedContent> lock(UUID targetId) {
        return jdbc.query(LOCK, (rs, row) -> {
            Map<String, Object> content = new LinkedHashMap<>();
            content.put("placeId", rs.getObject("place_id", UUID.class));
            content.put("text", rs.getString("body"));
            return new ReportedContent(rs.getLong("content_version"), content, false);
        }, targetId).stream().findFirst()
                .map(post -> new ReportedContent(post.version(), post.content(), jdbc.queryForObject(HAS_PHOTOS, Boolean.class, targetId)));
    }
}
