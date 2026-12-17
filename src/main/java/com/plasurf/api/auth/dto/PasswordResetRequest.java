package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.dto.SignupEmailVerificationRequest.StringTokenOnly;
import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 근거: plasurf-docs design/api/openapi/member/account-recovery.yaml SetPasswordRequest (token, password 필수, string)
 * 비밀번호는 앞뒤 공백까지 비밀번호라 그대로 둔다(PasswordPolicy, PasswordHasher).
 */
public record PasswordResetRequest(
        @NotNull @JsonDeserialize(using = StringTokenOnly.class) String token,
        @NotNull @JsonDeserialize(using = StringTokenOnly.class) String password) {

    /** 기본 toString은 토큰과 비밀번호를 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "PasswordResetRequest[token=<hidden>, password=<hidden>]";
    }
}
