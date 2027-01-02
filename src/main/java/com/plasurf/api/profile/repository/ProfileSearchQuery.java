package com.plasurf.api.profile.repository;

import com.plasurf.api.profile.dto.ProfileRef;
import com.plasurf.api.profile.entity.UsernameQuery;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 사용자명이 검색어로 시작하는 프로필 한 페이지. 닉네임은 보지 않는다.
 * 근거: plasurf-docs design/api/profiles.md "프로필 검색", policies/product-policy.md "프로필 기본 정보와 관계 목록"
 *
 * 볼 수 있는 프로필(VisibleProfileSql.visibleTo)만 넣는다: 비활성, 노출 제한, 양방향 차단은 빠지고 비공개는 남는다.
 * 정렬과 커서 비교에 COLLATE "C"를 쓰는 이유: 문서가 코드 포인트 순서를 정했고, DB 기본 정렬 규칙은 밑줄과 마침표를 무시하기도 한다.
 * 이 순서에서는 검색어와 정확히 같은 이름이 맨 앞이다.
 */
@Repository
@RequiredArgsConstructor
public class ProfileSearchQuery {

    private static final String FIND = "SELECT p.id, p.username, p.nickname, p.photo_media_id FROM profiles p "
            + "WHERE p.username LIKE :prefix ESCAPE '\\' AND " + VisibleProfileSql.visibleTo(":viewer", "p.id");

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * @param query canMatch()가 참인 검색어. 그러면 LIKE 특수문자는 밑줄만 남는다
     * @param after 이전 페이지 마지막 항목의 정렬 키. 첫 페이지면 null
     */
    public List<ProfileRef> findPage(UUID viewerId, UsernameQuery query, UsernameQuery.SortKey after, int fetchSize) {
        Map<String, Object> params = new HashMap<>();
        params.put("viewer", viewerId);
        params.put("prefix", query.value().replace("_", "\\_") + "%");
        params.put("limit", fetchSize);
        StringBuilder sql = new StringBuilder(FIND);
        if (after != null) {
            sql.append(" AND p.username COLLATE \"C\" > :after");
            params.put("after", after.username());
        }
        sql.append(" ORDER BY p.username COLLATE \"C\" LIMIT :limit");
        return jdbc.query(sql.toString(), params, (rs, row) -> ProfileRef.of(rs.getObject("id", UUID.class), rs.getString("username"),
                rs.getString("nickname"), rs.getObject("photo_media_id", UUID.class)));
    }
}
