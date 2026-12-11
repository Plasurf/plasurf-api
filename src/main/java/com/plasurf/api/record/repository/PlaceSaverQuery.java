package com.plasurf.api.record.repository;

import com.plasurf.api.profile.repository.VisibleProfileSql;
import com.plasurf.api.record.entity.SaverScope;
import com.plasurf.api.social.entity.ListedProfile;
import com.plasurf.api.social.entity.ListedProfile.SortKey;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 장소를 저장한 프로필 목록. 근거: plasurf-docs design/api/places-and-records.md "장소를 저장한 프로필 조회"
 *
 * 조건은 장소 상세의 수와 같다(PlaceSummaryQuery의 savedProfileCount, PlaceDetailQuery의 followingSavedProfileCount).
 * - visible: 현재 프로필 자신의 저장은 공개 범위와 노출 제한에 관계없이 넣고, 다른 프로필은 기록을 볼 수 있을 때만 넣는다.
 * - following: 현재 프로필이 팔로우하고 기록을 볼 수 있는 프로필만 넣는다.
 * 같은 프로필은 한 번만 나온다: 기록은 (프로필, 장소)마다 하나이고(data-model profile_places 고유 제약), 팔로우도 쌍마다 하나다.
 */
@Repository
@RequiredArgsConstructor
public class PlaceSaverQuery {

    private static final String SELECT = "SELECT p.id, p.username, p.nickname, p.photo_media_id, s.saved_at AS listed_at "
            + "FROM profile_places s JOIN profiles p ON p.id = s.profile_id ";
    private static final String VISIBLE = SELECT + "WHERE s.place_id = :place AND s.saved_at IS NOT NULL "
            + "AND (s.profile_id = :viewer OR " + VisibleProfileSql.recordVisibleTo(":viewer", "s.profile_id", "s.visibility") + ")";
    private static final String FOLLOWING = SELECT + "JOIN follows f ON f.followed_profile_id = s.profile_id AND f.follower_profile_id = :viewer "
            + "WHERE s.place_id = :place AND s.saved_at IS NOT NULL AND " + VisibleProfileSql.recordVisibleTo(":viewer", "s.profile_id", "s.visibility");

    private final NamedParameterJdbcTemplate jdbc;

    /** 저장 시각 내림차순, 같으면 프로필 ID 내림차순(문서). 커서 조건도 같은 순서의 행 비교다. */
    public List<ListedProfile> findPage(UUID viewer, UUID place, SaverScope scope, SortKey after, int fetchSize) {
        Map<String, Object> params = new HashMap<>();
        params.put("viewer", viewer);
        params.put("place", place);
        params.put("limit", fetchSize);
        StringBuilder sql = new StringBuilder(scope == SaverScope.VISIBLE ? VISIBLE : FOLLOWING);
        if (after != null) {
            sql.append(" AND (s.saved_at, p.id) < (:afterAt, :afterId)");
            params.put("afterAt", after.listedAt().atOffset(ZoneOffset.UTC));
            params.put("afterId", after.id());
        }
        sql.append(" ORDER BY s.saved_at DESC, p.id DESC LIMIT :limit");
        return jdbc.query(sql.toString(), params, (rs, row) -> new ListedProfile(rs.getObject("id", UUID.class), rs.getString("username"),
                rs.getString("nickname"), rs.getObject("photo_media_id", UUID.class), rs.getObject("listed_at", OffsetDateTime.class).toInstant()));
    }
}
