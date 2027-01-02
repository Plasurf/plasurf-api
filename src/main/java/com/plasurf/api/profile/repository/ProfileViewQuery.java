package com.plasurf.api.profile.repository;

import com.plasurf.api.profile.dto.ProfilePhoto;
import com.plasurf.api.profile.dto.ProfileView;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 다른 회원(viewer)이 연 프로필 하나의 ProfileView.
 * 근거: plasurf-docs design/api/profiles.md "다른 프로필 조회"(plasurf-docs PR #18), "프로필 응답 형식",
 *       policies/product-policy.md "프로필 기본 정보와 관계 목록", "저장 수와 관계 수"
 *
 * 판정 조각은 추천 프로필과 같은 ProfileViewSql이다. 숨김(삭제, 계정 비활성, 노출 제한)은 VisibleProfileSql.available로 거른다.
 * visibleTo가 아닌 이유: 차단 관계의 프로필은 404가 아니라 기본 정보만 준다.
 * 차단 관계면 bio와 visibility는 NULL, 두 canView는 거짓, 관계 수는 NULL이다(listsVisibleTo가 차단이면 거짓).
 * version은 신고용 콘텐츠 버전(profiles.content_version)이다. 차단 관계에서도 그대로 준다(design/api/profiles.md "다른 프로필 조회", plasurf-docs PR #23).
 */
@Repository
@RequiredArgsConstructor
public class ProfileViewQuery {

    private static final String LISTS_VISIBLE = ProfileViewSql.listsVisibleTo(":viewer", "p.id", "p.visibility");
    private static final String SQL = "SELECT p.id, p.username, p.nickname, p.photo_media_id, p.content_version, "
            + "CASE WHEN " + VisibleProfileSql.blockedEitherWay(":viewer", "p.id") + " THEN NULL ELSE p.bio END AS bio, "
            + ProfileViewSql.visibility(":viewer", "p.id", "p.visibility") + " AS visibility, "
            + LISTS_VISIBLE + " AS lists_visible, "
            + "CASE WHEN " + LISTS_VISIBLE + " THEN " + ProfileViewSql.followerCount(":viewer", "p.id") + " END AS follower_count, "
            + "CASE WHEN " + LISTS_VISIBLE + " THEN " + ProfileViewSql.followingCount(":viewer", "p.id") + " END AS following_count "
            + "FROM profiles p WHERE p.id = :target AND " + VisibleProfileSql.available("p.id");

    private static final String LIST_ACCESS = "SELECT " + LISTS_VISIBLE + " FROM profiles p "
            + "WHERE p.id = :target AND (p.id = :viewer OR " + VisibleProfileSql.available("p.id") + ")";

    /**
     * 열람 조건은 다른 프로필 조회(숨기지 않은 프로필)에 같은 계정의 활성 프로필을 더한 것이다. 더하는 이유: 노출 제한 중에도
     * 프로필 선택 화면에 자기 사진이 나와야 한다. 차단은 보지 않는다(프로필 조회가 차단 관계에도 사진 경로를 준다).
     */
    private static final String PHOTO_KEY = "SELECT m.storage_key FROM profiles p JOIN media m ON m.id = p.photo_media_id "
            + "WHERE p.id = :target AND p.photo_media_id = :media AND m.status = 'READY' "
            + "AND (" + VisibleProfileSql.available("p.id") + " OR (p.account_id = :account AND p.status = 'ACTIVE'))";

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * viewer 자신에게는 쓰지 않는다(자기 자신은 MyProfileQuery와 같은 판정이다).
     *
     * @return 없거나 숨김이면 빈 값
     */
    public Optional<ProfileView> findVisible(UUID viewerId, UUID targetId) {
        return jdbc.query(SQL, Map.of("viewer", viewerId, "target", targetId), ProfileViewQuery::map).stream().findFirst();
    }

    /**
     * 관계 목록과 저장 장소 목록의 열람 권한. 판정은 ProfileView의 두 canView와 같다.
     * viewer 자신은 노출 제한 중이어도 자기 목록을 본다(MyProfile의 두 canView는 true).
     *
     * @return 없거나 숨김이면 빈 값, 볼 수 없으면 false
     */
    public Optional<Boolean> findListAccess(UUID viewerId, UUID targetId) {
        return jdbc.query(LIST_ACCESS, Map.of("viewer", viewerId, "target", targetId), (rs, row) -> rs.getBoolean(1))
                .stream().findFirst();
    }

    /**
     * @param viewerAccountId 토큰의 계정 ID
     * @return 볼 수 있는 프로필의 지금 사진이고 READY면 객체 키, 아니면 빈 값
     */
    public Optional<String> findPhotoKey(UUID viewerAccountId, UUID targetId, UUID mediaId) {
        return jdbc.queryForList(PHOTO_KEY, Map.of("account", viewerAccountId, "target", targetId, "media", mediaId), String.class)
                .stream().findFirst();
    }

    private static ProfileView map(ResultSet rs, int row) throws SQLException {
        UUID id = rs.getObject("id", UUID.class);
        UUID mediaId = rs.getObject("photo_media_id", UUID.class);
        String visibility = rs.getString("visibility");
        boolean listsVisible = rs.getBoolean("lists_visible");
        return new ProfileView(id, rs.getString("username"), rs.getString("nickname"),
                mediaId == null ? null : ProfilePhoto.of(id, mediaId), rs.getString("bio"),
                visibility == null ? null : visibility.toLowerCase(Locale.ROOT), listsVisible, listsVisible,
                rs.getObject("follower_count", Long.class), rs.getObject("following_count", Long.class),
                Long.toString(rs.getLong("content_version")));
    }
}
