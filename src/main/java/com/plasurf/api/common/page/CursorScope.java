package com.plasurf.api.common.page;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 커서를 쓸 수 있는 범위: 같은 경로, 같은 조회 조건, 같은 접근 주체. 하나라도 다르면 400 INVALID_CURSOR다.
 * 근거: plasurf-docs design/api/README.md "페이지 조회"
 *
 * @param route 경로 구분값. 경로 변수가 있으면 값까지 넣는다(예: "profiles/{id}/followers:" + id). 목록 API마다 상수로 둔다
 * @param conditions limit와 cursor를 뺀 조회 조건. 없으면 빈 맵. 값이 없는 조건은 넣지 않는다(null 값은 받지 않는다). 비교는 맵 비교라 넣은 순서와 관계없다
 * @param viewer 접근 주체(현재 토큰의 프로필 ID). 로그인 없이 쓰는 목록이면 null
 */
public record CursorScope(String route, Map<String, String> conditions, UUID viewer) {

    public CursorScope {
        Objects.requireNonNull(route, "route");
        conditions = conditions == null ? Map.of() : Map.copyOf(conditions);
    }

    public static CursorScope of(String route, UUID viewer) {
        return new CursorScope(route, Map.of(), viewer);
    }
}
