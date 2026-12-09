package com.plasurf.api.common.error;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;

/**
 * 공통 오류 본문. 근거: plasurf-docs design/api/openapi/common.yaml "Error"
 * fieldErrors와 details는 해당할 때만 보낸다.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorResponse(
        String code,
        String message,
        String requestId,
        List<FieldError> fieldErrors,
        Map<String, Object> details) {

    public record FieldError(String field, String code) {
    }

    public static ErrorResponse of(String code, String message, String requestId) {
        return new ErrorResponse(code, message, requestId, null, null);
    }
}
