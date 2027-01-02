package com.plasurf.api.profile.repository;

import com.plasurf.api.profile.dto.ProfilePhoto;
import com.plasurf.api.profile.dto.ProfileView;
import com.plasurf.api.profile.entity.MutualFollowCandidate;
import com.plasurf.api.profile.entity.MutualFollowCandidate.SortKey;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 추천 프로필 한 페이지: 겹지인 후보와 다른 회원 기준 ProfileView.
 * 근거: plasurf-docs design/api/profiles.md "추천 프로필 조회", "프로필 응답 형식", design/decisions.md "자동 추천 후보"(PR 14),
 *       design/data-model.md follows, follow_requests, profile_blocks
 *
 * - 후보: viewer가 팔로우하는 F 가운데 viewer가 지금 볼 수 있는 F(VisibleProfileSql.visibleTo)가 팔로우하는 프로필.
 *   겹지인 수는 그런 F의 서로 다른 수다. follows의 PK가 (follower, followed)라 F마다 행이 하나지만 DISTINCT로 뜻을 드러낸다.
 * - 제외: viewer 자신, viewer와 같은 계정의 다른 프로필, viewer가 이미 팔로우하는 프로필, viewer가 보낸 대기 중(PENDING) 팔로우 요청의 대상,
 *   viewer가 지금 볼 수 없는 프로필(비활성, 노출 제한, 어느 방향이든 차단). 비공개 프로필은 포함한다.
 *   viewer 자신은 같은 계정 조건에도 걸리지만 문서에 따로 적힌 항목이라 조건도 따로 둔다(하나만 지워서는 테스트가 잡지 못한다. 2026-12-11 확인).
 * - 정렬: 겹지인 수 내림차순, 같으면 프로필 id 내림차순(PostgreSQL uuid 순서). 두 키를 모두 내림차순으로 맞춰 커서 조건을 행 비교 하나로 쓴다.
 *
 * 주의: 겹지인 수는 조회할 때마다 다시 센다. 페이지 사이에 팔로우가 바뀌면 후보의 수와 순위가 움직여, 이미 본 후보가 다음 페이지에 다시
 *       나오거나(수가 줄어 커서 뒤로 감) 보지 못한 후보가 건너뛰어질 수 있다(수가 늘어 커서 앞으로 감). 순위를 고정하려면 스냅샷이 필요한데
 *       문서에 그런 요구가 없고, 추천 목록이라 이 정도 흔들림은 받아들인다.
 *
 * ProfileView 값을 페이지 안쪽 쿼리 바깥에서 계산하는 이유: 관계 수 하위 쿼리를 LIMIT로 자른 페이지 행에만 돌린다.
 */
@Repository
@RequiredArgsConstructor
public class ProfileRecommendationQuery {

    private static final String CANDIDATES = "SELECT c.id, c.mutual_count FROM ("
            + "SELECT f2.followed_profile_id AS id, count(DISTINCT f1.followed_profile_id) AS mutual_count "
            + "FROM follows f1 JOIN follows f2 ON f2.follower_profile_id = f1.followed_profile_id "
            + "WHERE f1.follower_profile_id = :viewer AND " + VisibleProfileSql.visibleTo(":viewer", "f1.followed_profile_id") + " "
            + "GROUP BY f2.followed_profile_id) c "
            + "WHERE c.id <> :viewer "
            + "AND NOT EXISTS (SELECT 1 FROM profiles me JOIN profiles sib ON sib.account_id = me.account_id "
            + "WHERE me.id = :viewer AND sib.id = c.id) "
            + "AND NOT EXISTS (SELECT 1 FROM follows af WHERE af.follower_profile_id = :viewer AND af.followed_profile_id = c.id) "
            + "AND NOT EXISTS (SELECT 1 FROM follow_requests fr WHERE fr.requester_profile_id = :viewer AND fr.target_profile_id = c.id "
            + "AND fr.status = 'PENDING') "
            + "AND " + VisibleProfileSql.visibleTo(":viewer", "c.id") + " ";
    private static final String CANDIDATE_ORDER = "ORDER BY c.mutual_count DESC, c.id DESC LIMIT :limit";
    private static final String AFTER = "AND (c.mutual_count, c.id) < (:afterCount, :afterId) ";

    private static final String LISTS_VISIBLE = ProfileViewSql.listsVisibleTo(":viewer", "p.id", "p.visibility");
    private static final String VIEW = "SELECT p.id, p.username, p.nickname, p.photo_media_id, p.bio, "
            + ProfileViewSql.visibility(":viewer", "p.id", "p.visibility") + " AS visibility, "
            + LISTS_VISIBLE + " AS lists_visible, "
            + "CASE WHEN " + LISTS_VISIBLE + " THEN " + ProfileViewSql.followerCount(":viewer", "p.id") + " END AS follower_count, "
            + "CASE WHEN " + LISTS_VISIBLE + " THEN " + ProfileViewSql.followingCount(":viewer", "p.id") + " END AS following_count, "
            + "page.mutual_count "
            + "FROM (%s) page JOIN profiles p ON p.id = page.id "
            + "ORDER BY page.mutual_count DESC, page.id DESC";
    private static final String FIRST_PAGE = VIEW.formatted(CANDIDATES + CANDIDATE_ORDER);
    private static final String NEXT_PAGE = VIEW.formatted(CANDIDATES + AFTER + CANDIDATE_ORDER);

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * @param after 이전 페이지 마지막 후보의 정렬 키. 첫 페이지면 null
     * @param fetchSize 읽을 최대 건수(PageLimit.fetchSize)
     */
    public List<Found> findPage(UUID viewerProfileId, SortKey after, int fetchSize) {
        Map<String, Object> params = new HashMap<>();
        params.put("viewer", viewerProfileId);
        params.put("limit", fetchSize);
        if (after == null) {
            return jdbc.query(FIRST_PAGE, params, ProfileRecommendationQuery::map);
        }
        params.put("afterCount", after.mutualCount());
        params.put("afterId", after.id());
        return jdbc.query(NEXT_PAGE, params, ProfileRecommendationQuery::map);
    }

    /**
     * version은 null이다: 신고용 버전은 "신고 가능한 상세"에서만 제공한다(profiles.md "프로필 응답 형식" ProfileView,
     * "다른 프로필 조회"). 추천 목록에서 신고하려면 프로필 상세를 열어 그때의 version을 받는다.
     */
    private static Found map(ResultSet rs, int row) throws SQLException {
        UUID id = rs.getObject("id", UUID.class);
        UUID mediaId = rs.getObject("photo_media_id", UUID.class);
        String visibility = rs.getString("visibility");
        boolean listsVisible = rs.getBoolean("lists_visible");
        ProfileView view = new ProfileView(id, rs.getString("username"), rs.getString("nickname"),
                mediaId == null ? null : ProfilePhoto.of(id, mediaId), rs.getString("bio"),
                visibility == null ? null : visibility.toLowerCase(Locale.ROOT), listsVisible, listsVisible,
                rs.getObject("follower_count", Long.class), rs.getObject("following_count", Long.class), null);
        return new Found(new MutualFollowCandidate(id, Math.toIntExact(rs.getLong("mutual_count"))), view);
    }

    /** 후보(정렬 키와 사유)와 그 프로필의 ProfileView */
    public record Found(MutualFollowCandidate candidate, ProfileView view) {
    }
}
