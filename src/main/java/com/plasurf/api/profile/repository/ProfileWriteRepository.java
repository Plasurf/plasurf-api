package com.plasurf.api.profile.repository;

import com.plasurf.api.profile.entity.DefaultCandidate;
import com.plasurf.api.profile.entity.NewProfile;
import com.plasurf.api.profile.entity.ProfileDetails;
import com.plasurf.api.profile.entity.ProfileStatus;
import com.plasurf.api.profile.entity.ProfileVisibility;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 프로필 수정, 추가, 기본 지정. 부르는 쪽 트랜잭션 안에서 계정 행을 잠근 뒤 부른다.
 * 근거: plasurf-docs design/data-model.md profiles, profile_username_reservations
 * SQL로 쓰는 이유: 행 잠금과 버전 증가를 문장에 그대로 적는다. 같은 트랜잭션에서 응답을 SQL(MyProfileQuery)로 다시 읽어, 엔티티로
 * 바꾸면 flush 시점을 따로 맞춰야 한다.
 */
@Repository
@RequiredArgsConstructor
public class ProfileWriteRepository {

    /**
     * 관계 작업(FollowRepository.lockPair)과 같은 강도다. 그래서 팔로우 시작, 요청 결정, 차단은 공개 설정 변경이 커밋될 때까지 기다린다.
     * 이 행을 참조하는 다른 행 쓰기(KEY SHARE)는 막지 않는다.
     */
    private static final String LOCK_ACTIVE = "SELECT username, nickname, bio, photo_media_id, visibility FROM profiles "
            + "WHERE id = ? AND status = 'ACTIVE' FOR NO KEY UPDATE";
    private static final String UPDATE = "UPDATE profiles SET username = ?, nickname = ?, bio = ?, photo_media_id = ?, visibility = ?, "
            + "content_version = content_version + ?, updated_at = ? WHERE id = ?";
    private static final String COUNT_ACTIVE = "SELECT count(*) FROM profiles WHERE account_id = ? AND status = 'ACTIVE'";
    /** id는 PostgreSQL 18의 uuidv7()로 만든다(엔티티의 UUIDv7과 같은 이유). 버전은 DB 기본값 1로 시작한다. */
    private static final String INSERT = "INSERT INTO profiles (id, account_id, status, is_default, username, nickname, bio, visibility, "
            + "created_at, updated_at) VALUES (uuidv7(), ?, 'ACTIVE', false, ?, ?, ?, ?, ?, ?) RETURNING id";
    /** 만료됐지만 아직 정리되지 않은 예약이 남아 있을 수 있어 덮어쓴다. 유효한 예약은 남아 있을 수 없다(그 이름을 쓰고 있었다). */
    private static final String RESERVE = "INSERT INTO profile_username_reservations (username, reserved_until) VALUES (?, ?) "
            + "ON CONFLICT (username) DO UPDATE SET reserved_until = EXCLUDED.reserved_until";
    /**
     * 바꿀 두 행(지금 기본 프로필과 대상)을 ID 순서로 잠근다. 같은 계정의 두 프로필끼리 팔로우할 수 있고 lockPair가 ID 순서로 잠가서,
     * 여기서 순서를 정하지 않으면 서로 기다린다.
     */
    private static final String LOCK_DEFAULT_CANDIDATES = "SELECT id, status, is_default FROM profiles "
            + "WHERE account_id = ? AND (id = ? OR (status = 'ACTIVE' AND is_default)) ORDER BY id FOR NO KEY UPDATE";
    /** 부분 고유 인덱스(uq_profiles_active_default)가 행마다 바로 검사하므로 기본 표시를 먼저 내리고 올린다. */
    private static final String CLEAR_DEFAULT = "UPDATE profiles SET is_default = false, updated_at = ? "
            + "WHERE account_id = ? AND status = 'ACTIVE' AND is_default";
    private static final String MARK_DEFAULT = "UPDATE profiles SET is_default = true, updated_at = ? WHERE id = ?";
    /** 관계 작업(lockPair)과 같은 강도와 순서(ID 오름차순)다. 계정 조건으로 남의 프로필은 잠그지 않는다. */
    private static final String LOCK_FOR_DELETION = "SELECT id, status, is_default FROM profiles "
            + "WHERE account_id = ? AND id IN (?, ?) ORDER BY id FOR NO KEY UPDATE";
    /** FOR UPDATE는 이 행을 참조하는 쓰기(KEY SHARE)도 막는다. */
    private static final String LOCK_AGAINST_REFERENCES = "SELECT id FROM profiles WHERE id = ? FOR UPDATE";
    private static final String FIND_USERNAME = "SELECT username FROM profiles WHERE id = ?";
    private static final String MARK_DELETED = "UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, nickname = NULL, "
            + "bio = NULL, photo_media_id = NULL, visibility = NULL, deleted_at = ?, updated_at = ? WHERE id = ?";

    private final JdbcTemplate jdbc;

    /** @return 없거나 삭제된 프로필이면 빈 값 */
    public Optional<ProfileDetails> lockActive(UUID profileId) {
        return jdbc.query(LOCK_ACTIVE, (rs, row) -> new ProfileDetails(rs.getString("username"), rs.getString("nickname"), rs.getString("bio"),
                rs.getObject("photo_media_id", UUID.class), ProfileVisibility.valueOf(rs.getString("visibility"))), profileId).stream().findFirst();
    }

    /**
     * 전제조건: lockActive로 잠갔다.
     *
     * @param contentChanged 신고 증빙을 구분하는 내용이 바뀌었으면 true. 버전을 한 번 올린다
     * @throws org.springframework.dao.DuplicateKeyException 다른 프로필이 같은 사용자명을 쓴다
     */
    public void update(UUID profileId, ProfileDetails next, boolean contentChanged, Instant now) {
        jdbc.update(UPDATE, next.username(), next.nickname(), next.bio(), next.photoId(), next.visibility().name(), contentChanged ? 1 : 0,
                utc(now), profileId);
    }

    /** 비공개와 노출 제한 프로필도 센다. 전제조건: 계정 행을 잠갔다. 잠그지 않으면 동시에 만드는 요청이 같은 수를 본다. */
    public int countActive(UUID accountId) {
        return jdbc.queryForObject(COUNT_ACTIVE, Integer.class, accountId);
    }

    /** @throws org.springframework.dao.DuplicateKeyException 다른 프로필이 같은 사용자명을 쓴다 */
    public UUID insert(UUID accountId, NewProfile profile, ProfileVisibility visibility, Instant now) {
        return jdbc.queryForObject(INSERT, UUID.class, accountId, profile.username().value(), profile.nickname(), profile.bio(),
                visibility.name(), utc(now), utc(now));
    }

    public void reserve(String username, Instant until) {
        jdbc.update(RESERVE, username, utc(until));
    }

    /** @return 대상. 이 계정의 프로필이 아니거나 없으면 빈 값 */
    public Optional<DefaultCandidate> lockDefaultCandidate(UUID accountId, UUID profileId) {
        List<DefaultCandidate> locked = jdbc.query(LOCK_DEFAULT_CANDIDATES, (rs, row) -> new DefaultCandidate(rs.getObject("id", UUID.class),
                ProfileStatus.valueOf(rs.getString("status")), rs.getBoolean("is_default")), accountId, profileId);
        return locked.stream().filter(candidate -> candidate.id().equals(profileId)).findFirst();
    }

    /**
     * @param replacementId 없으면 null
     * @return 이 계정의 프로필만. 없거나 다른 계정의 프로필은 빠진다
     */
    public Map<UUID, DefaultCandidate> lockForDeletion(UUID accountId, UUID profileId, UUID replacementId) {
        return jdbc.query(LOCK_FOR_DELETION, (rs, row) -> new DefaultCandidate(rs.getObject("id", UUID.class),
                        ProfileStatus.valueOf(rs.getString("status")), rs.getBoolean("is_default")), accountId, profileId, replacementId)
                .stream().collect(Collectors.toMap(DefaultCandidate::id, Function.identity()));
    }

    public void lockAgainstReferences(UUID profileId) {
        jdbc.queryForList(LOCK_AGAINST_REFERENCES, UUID.class, profileId);
    }

    public String findUsername(UUID profileId) {
        return jdbc.queryForObject(FIND_USERNAME, String.class, profileId);
    }

    /** 전제조건: 잠근 활성 프로필이고, 기본 프로필이면 moveDefault로 기본 표시를 옮겼다. */
    public void markDeleted(UUID profileId, Instant now) {
        jdbc.update(MARK_DELETED, utc(now), utc(now), profileId);
    }

    /** 전제조건: 바꿀 프로필을 잠갔고 대상이 활성이다. */
    public void moveDefault(UUID accountId, UUID profileId, Instant now) {
        jdbc.update(CLEAR_DEFAULT, utc(now), accountId);
        jdbc.update(MARK_DEFAULT, utc(now), profileId);
    }

    /** PostgreSQL 드라이버가 Instant를 받지 않아 OffsetDateTime(UTC)으로 넘긴다. */
    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
