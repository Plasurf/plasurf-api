package com.plasurf.api.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

/**
 * 근거: plasurf-docs design/api/openapi/common.yaml EmailRequest (email 필수, format: email)
 * 앞뒤 공백은 형식 검사 전에 지운다. 정규화(EmailVerification.normalizeEmail)와 같은 기준으로 판단하려는 것이다.
 */
public record SignupEmailRequest(@NotBlank @Email String email) {

    public SignupEmailRequest {
        email = email == null ? null : email.strip();
    }

    /** 기본 toString은 이메일을 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "SignupEmailRequest[email=<hidden>]";
    }
}
