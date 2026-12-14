package com.plasurf.api.record.repository;

import com.plasurf.api.record.entity.PlaceRecordState;
import com.plasurf.api.record.entity.RecordVisibility;
import com.plasurf.api.record.entity.VisitStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 내 장소 기록 변경의 쓰기. 근거: plasurf-docs design/data-model.md profile_places, profile_place_photos,
 *       design/api/places-and-records.md "내 장소 기록 변경"(리뷰 버전부터는 같은 장소 기록을 잠근 트랜잭션에서 확인한다)
 */
@Repository
@RequiredArgsConstructor
public class PlaceRecordRepository {

    /**
     * 기록이 없으면 기본값 행을 먼저 만든다. 잠글 행이 있어야 같은 장소 기록의 첫 변경 두 건도 줄을 세울 수 있다.
     * 요청이 실패하면 트랜잭션이 이 행까지 되돌린다. 동시에 들어온 다른 트랜잭션이 이미 넣었으면 그 커밋을 기다렸다가 아무것도 하지 않는다.
     */
    private static final String CREATE = "INSERT INTO profile_places (id, profile_id, place_id, status, visibility, created_at, updated_at) "
            + "VALUES (uuidv7(), ?, ?, 'NONE', 'PUBLIC', ?, ?) ON CONFLICT (profile_id, place_id) DO NOTHING";
    private static final String LOCK = "SELECT id, saved_at, saved_icon_code, memo, status, visibility, review_id, review_version, rating, review, "
            + "review_created_at, review_updated_at FROM profile_places WHERE profile_id = ? AND place_id = ? FOR UPDATE";
    private static final String PHOTOS = "SELECT media_id FROM profile_place_photos WHERE profile_place_id = ? ORDER BY position";
    private static final String UPDATE = "UPDATE profile_places SET saved_at = ?, saved_icon_code = ?, memo = ?, status = ?, visibility = ?, "
            + "review_id = ?, review_version = ?, rating = ?, review = ?, review_created_at = ?, review_updated_at = ?, updated_at = ? WHERE id = ?";
    private static final String DELETE_PHOTOS = "DELETE FROM profile_place_photos WHERE profile_place_id = ?";
    private static final String INSERT_PHOTO = "INSERT INTO profile_place_photos (profile_place_id, media_id, position) VALUES (?, ?, ?)";
    private static final String DELETE_ALL_PHOTOS = "DELETE FROM profile_place_photos WHERE profile_place_id IN "
            + "(SELECT id FROM profile_places WHERE profile_id = ?)";
    private static final String DELETE_ALL = "DELETE FROM profile_places WHERE profile_id = ?";

    private final JdbcTemplate jdbc;

    /**
     * 현재 프로필의 이 장소 기록을 잠근다. 없으면 기본값 행을 만들고 잠근다.
     *
     * @param createdAt 새로 만들 때의 작성 시각과 수정 시각. 기존 행이면 쓰지 않는다
     */
    public LockedPlaceRecord lock(UUID profileId, UUID placeId, Instant createdAt) {
        jdbc.update(CREATE, profileId, placeId, utc(createdAt), utc(createdAt));
        LockedPlaceRecord locked = jdbc.queryForObject(LOCK, (rs, row) -> map(rs), profileId, placeId);
        List<UUID> photos = jdbc.queryForList(PHOTOS, UUID.class, locked.rowId());
        if (locked.state().review() == null) {
            return locked;
        }
        PlaceRecordState state = locked.state();
        PlaceRecordState.Review review = state.review();
        return new LockedPlaceRecord(locked.rowId(), new PlaceRecordState(state.savedAt(), state.savedIconCode(), state.memo(), state.status(),
                state.visibility(), new PlaceRecordState.Review(review.id(), review.version(), review.rating(), review.text(), photos,
                review.createdAt(), review.updatedAt())));
    }

    /** UUIDv7을 DB에서 받는 이유: 다른 ID(follow_requests 등)와 같은 생성 방식을 쓴다(PostgreSQL 18 uuidv7). */
    public UUID newReviewId() {
        return jdbc.queryForObject("SELECT uuidv7()", UUID.class);
    }

    /** 최종 상태를 한 번에 쓴다. 리뷰가 없으면 리뷰 열을 모두 비운다(data-model: ID, 버전, 두 시각은 함께 있거나 함께 빈다). */
    public void save(UUID rowId, PlaceRecordState state, Instant updatedAt) {
        PlaceRecordState.Review review = state.review();
        jdbc.update(UPDATE, utc(state.savedAt()), state.savedIconCode(), state.memo(), state.status().dbValue(), state.visibility().dbValue(),
                review == null ? null : review.id(), review == null ? null : review.version(), review == null ? null : review.rating(),
                review == null ? null : review.text(), review == null ? null : utc(review.createdAt()),
                review == null ? null : utc(review.updatedAt()), utc(updatedAt), rowId);
    }

    /** 리뷰 사진 연결을 표시 순서대로 바꾼다. 순번은 1부터 연속이다(data-model profile_place_photos). */
    public void replacePhotos(UUID rowId, List<UUID> mediaIds) {
        jdbc.update(DELETE_PHOTOS, rowId);
        for (int i = 0; i < mediaIds.size(); i++) {
            jdbc.update(INSERT_PHOTO, rowId, mediaIds.get(i), i + 1);
        }
    }

    /**
     * 프로필 삭제. 저장, 메모, 방문 상태, 대표 리뷰와 사진 연결을 모두 지운다. 전제조건: 계정 행과 프로필 행(FOR UPDATE)을 잠갔다.
     * 이미지 정리는 부르는 쪽이 소유 이미지 전체로 한다.
     */
    public void deleteAllOf(UUID profileId) {
        jdbc.update(DELETE_ALL_PHOTOS, profileId);
        jdbc.update(DELETE_ALL, profileId);
    }

    private static LockedPlaceRecord map(ResultSet rs) throws SQLException {
        UUID reviewId = rs.getObject("review_id", UUID.class);
        PlaceRecordState.Review review = reviewId == null ? null : new PlaceRecordState.Review(reviewId, rs.getLong("review_version"),
                rs.getBigDecimal("rating"), rs.getString("review"), List.of(), instant(rs, "review_created_at"), instant(rs, "review_updated_at"));
        return new LockedPlaceRecord(rs.getObject("id", UUID.class), new PlaceRecordState(instant(rs, "saved_at"), rs.getString("saved_icon_code"),
                rs.getString("memo"), VisitStatus.ofDbValue(rs.getString("status")), RecordVisibility.ofDbValue(rs.getString("visibility")), review));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /** PostgreSQL 드라이버가 Instant를 받지 않아 OffsetDateTime(UTC)으로 넘긴다. */
    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    /** @param rowId profile_places.id */
    public record LockedPlaceRecord(UUID rowId, PlaceRecordState state) {
    }
}
