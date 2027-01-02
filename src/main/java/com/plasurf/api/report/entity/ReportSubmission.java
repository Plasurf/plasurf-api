package com.plasurf.api.report.entity;

import java.util.UUID;

/**
 * 형식 검사를 마친 신고 접수 내용.
 *
 * @param version 신고자가 확인한 버전. 받은 문자열 그대로다(openapi common.yaml ContentVersion)
 * @param description 추가 설명. 없으면 null
 */
public record ReportSubmission(ReportTargetType targetType, UUID targetId, String version, ReportReason reason, String description) {

    /** 설명은 로그에 남기지 않는 값이라 뺀다(docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "ReportSubmission[targetType=" + targetType + ", targetId=" + targetId + "]";
    }
}
