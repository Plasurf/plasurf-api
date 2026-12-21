package com.plasurf.api.report.entity;

import java.util.Arrays;
import java.util.Optional;

/** 신고 사유. 이름이 곧 DB 값이다. 근거: plasurf-docs design/data-model.md "신고 사유 저장 값", openapi common.yaml ReportReason */
public enum ReportReason {

    SPAM("spam"),
    HARASSMENT("harassment"),
    HATE("hate"),
    SEXUAL_CONTENT("sexualContent"),
    IMPERSONATION("impersonation"),
    OTHER("other");

    private final String code;

    ReportReason(String code) {
        this.code = code;
    }

    /** @return 정하지 않은 값이면 빈 값 */
    public static Optional<ReportReason> ofCode(String code) {
        return Arrays.stream(values()).filter(reason -> reason.code.equals(code)).findFirst();
    }

    public String dbValue() {
        return name();
    }
}
