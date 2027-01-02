package com.plasurf.api.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

/**
 * 근거: plasurf-docs design/api/openapi/common.yaml EmailRequest
 * 형식 검사는 가입(SignupEmailRequest)과 같다.
 */
public record PasswordResetLinkRequest(@NotBlank @Email String email) {

    public PasswordResetLinkRequest {
        email = email == null ? null : email.strip();
    }

    /** 기본 toString은 이메일을 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "PasswordResetLinkRequest[email=<hidden>]";
    }
}
