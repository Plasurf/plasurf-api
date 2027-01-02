package com.plasurf.api.report.repository;

import com.plasurf.api.record.repository.PlaceReviewQuery;
import com.plasurf.api.report.entity.ReportTargetType;
import com.plasurf.api.report.entity.ReportedContent;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 대상 ID는 기록 행의 ID가 아니라 review_id다. 리뷰를 지우면 비고, 다시 쓰면 새 ID가 된다(data-model profile_places). */
@Repository
@RequiredArgsConstructor
class ReportedReviewReader implements ReportTargetReader {

    private static final String OWNER = "SELECT profile_id FROM profile_places WHERE review_id = ?";
    private static final String LOCK = "SELECT review_version, place_id, rating, review FROM profile_places WHERE review_id = ? FOR SHARE";
    private static final String PHOTO_KEYS = "SELECT m.storage_key FROM profile_place_photos ph "
            + "JOIN profile_places pp ON pp.id = ph.profile_place_id JOIN media m ON m.id = ph.media_id "
            + "WHERE pp.review_id = ? ORDER BY ph.position";

    private final PlaceReviewQuery placeReviewQuery;
    private final JdbcTemplate jdbc;

    @Override
    public ReportTargetType type() {
        return ReportTargetType.REVIEW;
    }

    /** 리뷰 ID로 대표 리뷰 조회와 같다. */
    @Override
    public boolean isVisible(UUID viewerId, UUID targetId) {
        return placeReviewQuery.findById(viewerId, targetId).isPresent();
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
            content.put("rating", rs.getBigDecimal("rating"));
            content.put("text", rs.getString("review"));
            return new ReportedContent(rs.getLong("review_version"), content, List.of());
        }, targetId).stream().findFirst()
                .map(review -> new ReportedContent(review.version(), review.content(), jdbc.queryForList(PHOTO_KEYS, String.class, targetId)));
    }
}
