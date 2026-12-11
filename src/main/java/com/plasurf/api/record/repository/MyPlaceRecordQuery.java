package com.plasurf.api.record.repository;

import com.plasurf.api.profile.repository.VisibleProfileSql;
import com.plasurf.api.record.entity.MyPlaceRecord;
import com.plasurf.api.record.entity.MyPlaceRecord.SortKey;
import com.plasurf.api.record.entity.MyPlaceRecordFilter;
import com.plasurf.api.record.entity.RecordView;
import com.plasurf.api.record.entity.RecordVisibility;
import com.plasurf.api.record.entity.VisitStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 현재 프로필의 장소 기록 한 페이지를 조건과 정렬 순서대로 읽는다. 장소 요약과 대표 리뷰 내용은 따로 읽는다.
 * 근거: plasurf-docs design/api/places-and-records.md "내 장소 기록 목록 조회", design/data-model.md profile_places
 *
 * - 본인 기록이라 공개 범위, 노출 제한, 장소 영업 상태로 거르지 않는다(폐업 장소도 유지: places-and-records "장소 응답 형식").
 * - 대표 리뷰의 노출 제한은 거르지 않고 restricted로 알려 준다(components.yaml OwnReview).
 * - 조건 SQL은 이 클래스의 상수만 이어 붙인다. 요청 값(검색어 등)은 모두 이름 있는 파라미터로 넘긴다.
 */
@Repository
@RequiredArgsConstructor
public class MyPlaceRecordQuery {

    private static final String SELECT = "SELECT pp.place_id, pp.saved_at, pp.saved_icon_code, pp.memo, pp.status, pp.visibility, "
            + "pp.review_id, pp.updated_at, "
            + VisibleProfileSql.restricted(VisibleProfileSql.Target.REPRESENTATIVE_REVIEW, "pp.review_id") + " AS review_restricted "
            + "FROM profile_places pp JOIN places pl ON pl.id = pp.place_id "
            + "WHERE pp.profile_id = :profile";
    private static final String SAVED = "pp.saved_at IS NOT NULL";
    /** 메모, 방문 상태, 대표 리뷰 중 하나라도 있다. 저장 해제 뒤 메모만 남은 기록도 여기 든다. */
    private static final String RECORDED = "(pp.memo IS NOT NULL OR pp.status <> 'NONE' OR pp.review_id IS NOT NULL)";
    /**
     * 장소명 부분 일치, 대소문자 무시. 검색어의 LIKE 특수문자는 escapeLike로 글자 그대로 찾게 한다.
     * ESCAPE를 적는 이유: PostgreSQL 기본 이스케이프 문자도 역슬래시지만, 설정과 관계없이 escapeLike와 짝이 맞는 것을 드러낸다.
     */
    private static final String NAME_MATCHES = "pl.name ILIKE '%' || :name || '%' ESCAPE '\\'";

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * @param after 이전 페이지 마지막 기록의 정렬 키(같은 view에서 발급). 첫 페이지면 null
     * @param fetchSize 읽을 최대 건수(PageLimit.fetchSize)
     */
    public List<MyPlaceRecord> findPage(UUID profileId, MyPlaceRecordFilter filter, SortKey after, int fetchSize) {
        String sortColumn = filter.view().ordersBySavedAt() ? "pp.saved_at" : "pp.updated_at";
        StringBuilder sql = new StringBuilder(SELECT).append(" AND ").append(viewCondition(filter.view()));
        Map<String, Object> params = new HashMap<>();
        params.put("profile", profileId);
        params.put("limit", fetchSize);
        if (filter.visitStatus() != null) {
            sql.append(" AND pp.status = :status");
            params.put("status", filter.visitStatus().dbValue());
        }
        if (filter.visibility() != null) {
            sql.append(" AND pp.visibility = :visibility");
            params.put("visibility", filter.visibility().dbValue());
        }
        if (filter.placeName() != null) {
            sql.append(" AND ").append(NAME_MATCHES);
            params.put("name", escapeLike(filter.placeName()));
        }
        if (after != null) {
            sql.append(" AND (").append(sortColumn).append(", pp.place_id) < (:afterAt, :afterId)");
            params.put("afterAt", utc(after.at()));
            params.put("afterId", after.placeId());
        }
        sql.append(" ORDER BY ").append(sortColumn).append(" DESC, pp.place_id DESC LIMIT :limit");
        return jdbc.query(sql.toString(), params, MyPlaceRecordQuery::map);
    }

    /**
     * 장소 하나의 내 기록. 목록과 같은 열과 판정(restricted)으로 읽는다.
     *
     * @return 기록이 없으면 빈 값
     */
    public Optional<MyPlaceRecord> findOne(UUID profileId, UUID placeId) {
        return jdbc.query(SELECT + " AND pp.place_id = :place", Map.of("profile", profileId, "place", placeId), MyPlaceRecordQuery::map)
                .stream().findFirst();
    }

    private static String viewCondition(RecordView view) {
        return switch (view) {
            case SAVED -> SAVED;
            case RECORDED -> RECORDED;
            case ALL -> "(" + SAVED + " OR " + RECORDED + ")";
        };
    }

    /** LIKE 패턴의 특수문자(%, _)와 이스케이프 문자(\)를 글자로 찾게 앞에 역슬래시를 붙인다. 역슬래시를 먼저 바꿔야 두 번 붙지 않는다. */
    static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static MyPlaceRecord map(ResultSet rs, int row) throws SQLException {
        return new MyPlaceRecord(rs.getObject("place_id", UUID.class), instant(rs, "saved_at"), rs.getString("saved_icon_code"),
                rs.getString("memo"), VisitStatus.ofDbValue(rs.getString("status")), RecordVisibility.ofDbValue(rs.getString("visibility")),
                rs.getObject("review_id", UUID.class), rs.getBoolean("review_restricted"), instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /** PostgreSQL 드라이버가 Instant를 받지 않아 OffsetDateTime(UTC)으로 넘긴다(MyNotificationsQuery와 같다). */
    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
