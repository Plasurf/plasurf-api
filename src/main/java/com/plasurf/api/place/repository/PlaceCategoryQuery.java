package com.plasurf.api.place.repository;

import com.plasurf.api.place.dto.PlaceSummary;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 화면에 보여 줄 장소 분류를 읽는다. 근거: plasurf-docs design/api/places-and-records.md "장소 분류와 저장 아이콘 조회",
 *       design/data-model.md place_categories
 *
 * 정렬: sort_order 오름차순, 같으면 code의 코드 포인트 순서(로케일과 무관). 근거: 같은 문서 "장소 분류와 저장 아이콘 조회" 처리 조건
 *   (plasurf-docs PR 17). COLLATE "C"를 쓰는 이유: DB 기본 정렬 규칙(로케일)은 밑줄을 무시하기도 해서 환경마다 순서가 달라질 수 있다.
 */
@Repository
@RequiredArgsConstructor
public class PlaceCategoryQuery {

    private static final String ACTIVE = "SELECT code, name, icon_code FROM place_categories WHERE active "
            + "ORDER BY sort_order, code COLLATE \"C\"";

    private final JdbcTemplate jdbc;

    public List<PlaceSummary.Category> findActive() {
        return jdbc.query(ACTIVE, (rs, row) -> new PlaceSummary.Category(rs.getString("code"), rs.getString("name"), rs.getString("icon_code")));
    }
}
