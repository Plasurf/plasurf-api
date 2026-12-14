package com.plasurf.api.social.repository;

import com.plasurf.api.social.entity.ListedProfile;
import com.plasurf.api.social.entity.ListedProfile.SortKey;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 프로필 차단(profile_blocks). 관계 정리는 부르는 쪽(BlockService)이 같은 트랜잭션에서 한다.
 * 근거: plasurf-docs design/data-model.md "profile_blocks", design/api/social.md "프로필 차단", "프로필 차단 해제", "목록"
 */
@Repository
@RequiredArgsConstructor
public class BlockRepository {

    /** 이미 차단했으면 처음 차단 시각을 그대로 둔다(목록 정렬이 차단 시각이라 반복 요청으로 순서가 바뀌지 않게). */
    private static final String INSERT = "INSERT INTO profile_blocks (blocker_profile_id, blocked_profile_id, created_at) VALUES (?, ?, ?) "
            + "ON CONFLICT (blocker_profile_id, blocked_profile_id) DO NOTHING";
    private static final String DELETE = "DELETE FROM profile_blocks WHERE blocker_profile_id = ? AND blocked_profile_id = ?";

    /**
     * 삭제되지 않은 차단 대상(social.md "목록"). 친한 친구 목록과 달리 열람 조건(계정 상태, 노출 제한, 상대의 차단)은 보지 않는다:
     * 본인이 설정한 차단을 확인하고 해제하는 목록이다(social.md "차단한 프로필 목록 조회").
     */
    private static final String BLOCKED = "SELECT p.id, p.username, p.nickname, p.photo_media_id, b.created_at AS listed_at "
            + "FROM profile_blocks b JOIN profiles p ON p.id = b.blocked_profile_id "
            + "WHERE b.blocker_profile_id = :viewer AND p.status <> 'DELETED'";

    /** 차단 목록에 보일 수 있는 대상인지. 목록(BLOCKED)과 같은 조건이다: 삭제되지 않은 프로필. */
    private static final String LISTABLE = "SELECT EXISTS (SELECT 1 FROM profiles p WHERE p.id = ? AND p.status <> 'DELETED')";

    /** 서로 관계가 있는 두 프로필을 동시에 지우면 같은 행들을 지운다. 정해진 순서로 먼저 잠가 교착되지 않게 한다. */
    private static final String DELETE_ALL_OF = "WITH l AS (SELECT blocker_profile_id, blocked_profile_id FROM profile_blocks "
            + "WHERE blocker_profile_id = ? OR blocked_profile_id = ? ORDER BY blocker_profile_id, blocked_profile_id FOR UPDATE) "
            + "DELETE FROM profile_blocks t USING l WHERE t.blocker_profile_id = l.blocker_profile_id AND t.blocked_profile_id = l.blocked_profile_id";

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;

    public void insert(UUID blockerId, UUID blockedId, Instant now) {
        jdbc.update(INSERT, blockerId, blockedId, now.atOffset(ZoneOffset.UTC));
    }

    /**
     * 차단 해제의 대상 확인. 계정 상태, 노출 제한, 상대의 차단은 보지 않는다(social.md "대상 확인과 반복 요청"의 차단 해제 예외,
     * plasurf-docs PR #23).
     */
    public boolean listable(UUID profileId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(LISTABLE, Boolean.class, profileId));
    }

    /** 없으면 아무것도 하지 않는다. 이전 관계는 복구하지 않는다. */
    public void delete(UUID blockerId, UUID blockedId) {
        jdbc.update(DELETE, blockerId, blockedId);
    }

    /**
     * @param after 이전 페이지 마지막 항목의 정렬 키. 첫 페이지면 null
     * @param fetchSize 읽을 최대 건수(PageLimit.fetchSize)
     */
    public List<ListedProfile> findBlocked(UUID viewerId, SortKey after, int fetchSize) {
        return ListedProfileSql.findPage(namedJdbc, BLOCKED, "b.created_at", viewerId, after, fetchSize);
    }

    /** 프로필 삭제. 두 방향의 차단을 모두 지운다. */
    public void deleteAllOf(UUID profileId) {
        jdbc.update(DELETE_ALL_OF, profileId, profileId);
    }
}
