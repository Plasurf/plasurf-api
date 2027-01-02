package com.plasurf.api.record.entity;

import java.util.Arrays;

/**
 * 내 장소 기록의 방문 상태. 근거: plasurf-docs design/data-model.md profile_places.status(NONE, WANT_TO_VISIT, VISITED),
 *       design/api/openapi/member/components.yaml VisitStatus(wantToGo, visited 또는 null)
 */
public enum VisitStatus {
    NONE(null, "NONE"),
    WANT_TO_GO("wantToGo", "WANT_TO_VISIT"),
    VISITED("visited", "VISITED");

    private final String code;
    private final String dbValue;

    VisitStatus(String code, String dbValue) {
        this.code = code;
        this.dbValue = dbValue;
    }

    /** API 값. 방문 상태가 없으면(NONE) null */
    public String code() {
        return code;
    }

    public String dbValue() {
        return dbValue;
    }

    /** @throws IllegalStateException 스키마 CHECK 밖의 값. 데이터가 깨진 것이라 조용히 넘기지 않는다 */
    public static VisitStatus ofDbValue(String value) {
        return Arrays.stream(values()).filter(status -> status.dbValue.equals(value)).findFirst()
                .orElseThrow(() -> new IllegalStateException("알 수 없는 방문 상태"));
    }
}
