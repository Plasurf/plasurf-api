package com.plasurf.api.social.repository;

import com.plasurf.api.profile.repository.ProfileViewSql;
import com.plasurf.api.social.entity.ConnectionDirection;
import com.plasurf.api.social.entity.ListedProfile;
import com.plasurf.api.social.entity.ListedProfile.SortKey;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 프로필 하나의 팔로워 또는 팔로잉 한 페이지. 팔로우한 시각 내림차순, 같으면 상대 프로필 ID 내림차순이다.
 * 근거: plasurf-docs design/api/profiles.md "팔로워와 팔로잉 목록 조회", policies/product-policy.md "저장 수와 관계 수"
 *
 * 거르는 조건은 ProfileView의 관계 수와 같은 ProfileViewSql.countable이다. 목록의 항목 수와 수가 어긋나지 않게 한 곳을 쓴다.
 * 목록을 열 수 있는지는 부르는 쪽이 먼저 확인한다(ProfileViewService.requireListAccess).
 */
@Repository
@RequiredArgsConstructor
public class ConnectionQuery {

    private static final String FOLLOWERS = sql("f.follower_profile_id", "f.followed_profile_id");
    private static final String FOLLOWING = sql("f.followed_profile_id", "f.follower_profile_id");

    private final NamedParameterJdbcTemplate jdbc;

    public List<ListedProfile> findPage(UUID viewerId, UUID targetId, ConnectionDirection direction, SortKey after, int fetchSize) {
        String base = switch (direction) {
            case FOLLOWERS -> FOLLOWERS;
            case FOLLOWING -> FOLLOWING;
        };
        return ListedProfileSql.findPage(jdbc, base, "f.created_at", viewerId, Map.of("target", targetId), after, fetchSize);
    }

    private static String sql(String counterpartColumn, String targetColumn) {
        return "SELECT p.id, p.username, p.nickname, p.photo_media_id, f.created_at AS listed_at "
                + "FROM follows f JOIN profiles p ON p.id = " + counterpartColumn + " "
                + "WHERE " + targetColumn + " = :target AND " + ProfileViewSql.countable(":viewer", "p.id");
    }
}
