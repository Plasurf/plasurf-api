package com.plasurf.api.report.dto;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.json.JsonBody;
import com.plasurf.api.common.text.InputText;
import com.plasurf.api.report.entity.ReportReason;
import com.plasurf.api.report.entity.ReportSubmission;
import com.plasurf.api.report.entity.ReportTargetType;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 신고 접수 본문을 읽어 형식과 값 범위를 검사한다. 오류는 모두 400 VALIDATION_FAILED다.
 * 정하지 않은 필드는 무시한다: 게시글 작성처럼 ReportCreate 스키마가 막지 않는다.
 * 근거: plasurf-docs design/api/social.md "신고 접수", openapi member/reports.yaml ReportCreate
 */
public final class ReportRequest {

    /** 근거: plasurf-docs design/api/social.md "알림 형식과 신고 처리", data-model reports.description */
    static final int DESCRIPTION_MAX_LENGTH = 1_000;
    /** openapi common.yaml ContentVersion pattern */
    private static final Pattern VERSION = Pattern.compile("^[1-9][0-9]*$");

    private ReportRequest() {
    }

    /** @throws ApiException 400 VALIDATION_FAILED(JSON이 아님 포함) */
    public static ReportSubmission parse(JsonMapper mapper, byte[] body) {
        JsonNode root = JsonBody.object(JsonBody.read(mapper, body));
        ReportTargetType targetType = ReportTargetType.ofCode(JsonBody.string(root.get("targetType"))).orElseThrow(ReportRequest::invalid);
        String version = JsonBody.string(root.get("version"));
        if (!VERSION.matcher(version).matches()) {
            throw invalid();
        }
        ReportReason reason = ReportReason.ofCode(JsonBody.string(root.get("reason"))).orElseThrow(ReportRequest::invalid);
        // 생략할 수 있지만 null은 받지 않는다(스키마가 type: string). 정리한 뒤 비면 미입력(null)으로 저장한다(InputText).
        String description = root.has("description") ? InputText.optional(JsonBody.string(root.get("description")), DESCRIPTION_MAX_LENGTH) : null;
        return new ReportSubmission(targetType, JsonBody.uuid(root.get("targetId")), version, reason, description);
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED);
    }
}
