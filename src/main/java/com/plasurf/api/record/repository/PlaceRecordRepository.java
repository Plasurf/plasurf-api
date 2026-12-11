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

    /**
     * 토큰의 계정 행. NO KEY UPDATE로도 계정 파기와 탈퇴의 계정 잠금(FOR UPDATE 또는 NO KEY UPDATE)과 부딪히고,
     * 계정을 FK로 참조하는 다른 행 쓰기(KEY SHARE)는 막지 않는다.
     */
    private static final String LOCK_ACCOUNT = "SELECT id FROM accounts WHERE id = ? FOR NO KEY UPDATE";

    /**
     * KEY SHARE로 고른 이유: 기록 행 INSERT의 FK 확인이 거는 잠금과 같은 강도라 추가로 막는 것이 없다. 프로필 행 삭제와 키 변경만 커밋까지
     * 기다리게 하고, 상태와 표시 정보 변경(FOR NO KEY UPDATE)과 다른 기록 쓰기의 FK 확인(KEY SHARE)은 막지 않는다.
     * 계정 파기는 프로필 행을 지우지 않고 상태와 식별 정보만 바꾸므로(data-lifecycle "계정 파기" 4단계) 이 잠금과 서로 기다리지 않는다.
     */
    private static final String HOLD_PROFILE = "SELECT id FROM profiles WHERE id = ? FOR KEY SHARE";

    private final JdbcTemplate jdbc;

    /**
     * 기록 행을 만들기 전에 프로필 행이 커밋까지 남아 있게 한다. 다시 확인(MemberPrincipalResolver.recheck)과 INSERT 사이에 행이 사라져
     * FK 오류가 나지 않게 한다. 행이 이미 없으면 아무것도 잠그지 않고, 이어지는 다시 확인이 인증 계층과 같은 401로 끝낸다.
     */
    public void holdProfile(UUID profileId) {
        jdbc.queryForList(HOLD_PROFILE, UUID.class, profileId);
    }

    /**
     * 리뷰 사진을 바꿀 수 있는 변경에서 기록 행보다 먼저 부른다(잠금 순서는 PlaceRecordWriteService.patch).
     * 행이 없어도 예외를 내지 않는다. 계정이 없거나 쓸 수 없는지는 잠근 뒤의 다시 확인이 인증 계층과 같은 오류로 판정한다.
     */
    public void lockAccount(UUID accountId) {
        jdbc.queryForList(LOCK_ACCOUNT, UUID.class, accountId);
    }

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
