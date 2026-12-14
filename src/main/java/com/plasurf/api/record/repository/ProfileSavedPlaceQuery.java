package com.plasurf.api.record.repository;

import com.plasurf.api.place.repository.PlaceNameSql;
import com.plasurf.api.profile.repository.VisibleProfileSql;
import com.plasurf.api.record.entity.MyPlaceRecord.SortKey;
import com.plasurf.api.record.entity.SavedPlace;
import java.sql.ResultSet;
import java.sql.SQLException;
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
 * 프로필 하나가 저장한 장소 가운데 열람자가 볼 수 있는 것 한 페이지.
 * 근거: plasurf-docs design/api/profiles.md "프로필이 저장한 장소 조회", policies/product-policy.md "장소 저장 사실과 대표 리뷰"
 *
 * 저장마다의 공개 범위 조건은 장소의 저장 프로필 목록(PlaceSaverQuery)과 같다: 본인 저장은 모두, 다른 프로필의 저장은 볼 수 있을 때만.
 * 목록을 열 수 있는지(비공개, 차단)는 부르는 쪽이 먼저 확인한다(ProfileViewService.requireListAccess).
 */
@Repository
@RequiredArgsConstructor
public class ProfileSavedPlaceQuery {

    private static final String FIND = "SELECT s.place_id, s.saved_at, s.saved_icon_code FROM profile_places s "
            + "JOIN places pl ON pl.id = s.place_id "
            + "WHERE s.profile_id = :target AND s.saved_at IS NOT NULL "
            + "AND (s.profile_id = :viewer OR " + VisibleProfileSql.recordVisibleTo(":viewer", "s.profile_id", "s.visibility") + ")";

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * @param placeName 정리한 장소명 검색어. 조건이 없으면 null
     * @param after 이전 페이지 마지막 항목의 정렬 키. 첫 페이지면 null
     */
    public List<SavedPlace> findPage(UUID viewerId, UUID targetId, String placeName, SortKey after, int fetchSize) {
        Map<String, Object> params = new HashMap<>();
        params.put("viewer", viewerId);
        params.put("target", targetId);
        params.put("limit", fetchSize);
        StringBuilder sql = new StringBuilder(FIND);
        if (placeName != null) {
            sql.append(" AND ").append(PlaceNameSql.NAME_MATCHES);
            params.put("name", PlaceNameSql.escapeLike(placeName));
        }
        if (after != null) {
            sql.append(" AND (s.saved_at, s.place_id) < (:afterAt, :afterId)");
            params.put("afterAt", after.at().atOffset(ZoneOffset.UTC));
            params.put("afterId", after.placeId());
        }
        sql.append(" ORDER BY s.saved_at DESC, s.place_id DESC LIMIT :limit");
        return jdbc.query(sql.toString(), params, ProfileSavedPlaceQuery::map);
    }

    private static SavedPlace map(ResultSet rs, int row) throws SQLException {
        return new SavedPlace(rs.getObject("place_id", UUID.class), rs.getObject("saved_at", OffsetDateTime.class).toInstant(),
                rs.getString("saved_icon_code"));
    }
}
