package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.dto.SignupEmailVerificationRequest.StringTokenOnly;
import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 근거: plasurf-docs design/api/openapi/member/account-recovery.yaml LinkTokenRequest (token 필수, string)
 * 없거나 문자열이 아니면 400 VALIDATION_FAILED다. 문자열이면 형식이 틀려도 404 LINK_INVALID로 서비스가 판단한다(작업 지시 "정해진 것").
 */
public record LinkTokenRequest(@NotNull @JsonDeserialize(using = StringTokenOnly.class) String token) {

    /** 기본 toString은 토큰을 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "LinkTokenRequest[token=<hidden>]";
    }
}
