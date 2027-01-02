package com.plasurf.api.report.entity;

import java.util.Arrays;
import java.util.Optional;

/** 신고 대상 종류. 근거: plasurf-docs openapi member/reports.yaml ReportCreate.targetType, design/data-model.md report_snapshots.target_type */
public enum ReportTargetType {

    PROFILE("profile", "PROFILE"),
    POST("post", "POST"),
    REVIEW("review", "REPRESENTATIVE_REVIEW");

    private final String code;
    private final String dbValue;

    ReportTargetType(String code, String dbValue) {
        this.code = code;
        this.dbValue = dbValue;
    }

    /** @return 정하지 않은 값이면 빈 값 */
    public static Optional<ReportTargetType> ofCode(String code) {
        return Arrays.stream(values()).filter(type -> type.code.equals(code)).findFirst();
    }

    public String dbValue() {
        return dbValue;
    }
}
