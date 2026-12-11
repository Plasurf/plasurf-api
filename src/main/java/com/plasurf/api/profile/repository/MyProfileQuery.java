package com.plasurf.api.profile.repository;

import com.plasurf.api.profile.dto.MyProfileResponse;
import com.plasurf.api.profile.dto.ProfilePhoto;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 내 프로필 한 건. 근거: plasurf-docs design/api/profiles.md "내 프로필 조회", "프로필 응답 형식"
 * SQL로 읽는 이유: 프로필 열, 노출 제한, 관계 수를 한 번에 읽는다.
 * 본인의 저장 장소와 관계 목록은 늘 볼 수 있어 두 canView 값은 true다.
 * 사진 미디어의 상태는 보지 않는다: 문서상 ready가 된 미디어만 프로필에 연결되고, 미디어 업로드 기능은 아직 없다.
 */
@Repository
@RequiredArgsConstructor
public class MyProfileQuery {

    private static final String SQL = "SELECT p.id, p.username, p.nickname, p.bio, p.photo_media_id, p.visibility, p.is_default, "
            + "p.content_version, " + VisibleProfileSql.restricted("p.id") + " AS restricted, "
            + "(SELECT count(*) FROM follows f WHERE f.followed_profile_id = p.id AND "
            + VisibleProfileSql.visibleTo("p.id", "f.follower_profile_id") + ") AS follower_count, "
            + "(SELECT count(*) FROM follows f WHERE f.follower_profile_id = p.id AND "
            + VisibleProfileSql.visibleTo("p.id", "f.followed_profile_id") + ") AS following_count "
            + "FROM profiles p WHERE p.id = ? AND p.status = 'ACTIVE'";

    private final JdbcTemplate jdbc;

    public Optional<MyProfileResponse> findActive(UUID profileId) {
        return jdbc.query(SQL, (rs, row) -> {
            UUID id = rs.getObject("id", UUID.class);
            UUID mediaId = rs.getObject("photo_media_id", UUID.class);
            return new MyProfileResponse(id, rs.getString("username"), rs.getString("nickname"),
                    mediaId == null ? null : ProfilePhoto.of(id, mediaId), rs.getString("bio"),
                    rs.getString("visibility").toLowerCase(Locale.ROOT), true, true,
                    rs.getLong("follower_count"), rs.getLong("following_count"), Long.toString(rs.getLong("content_version")),
                    rs.getBoolean("is_default"), rs.getBoolean("restricted"));
        }, profileId).stream().findFirst();
    }
}
