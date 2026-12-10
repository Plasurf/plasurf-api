package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.dto.SignupEmailVerificationRequest.StringTokenOnly;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 근거: plasurf-docs design/api/openapi/member/authentication.yaml LoginRequest (email 필수, format: email / password 필수, string)
 * 문자열이 아닌 값은 StringTokenOnly가 400 VALIDATION_FAILED로 막는다. 이메일 앞뒤 공백은 가입(SignupEmailRequest)처럼 형식 검사 전에 지운다.
 * 비밀번호는 앞뒤 공백까지 비밀번호라 그대로 둔다(PasswordHasher).
 */
public record LoginRequest(
        @NotBlank @Email @JsonDeserialize(using = StringTokenOnly.class) String email,
        @NotNull @JsonDeserialize(using = StringTokenOnly.class) String password) {

    public LoginRequest {
        email = email == null ? null : email.strip();
    }

    /** 기본 toString은 이메일과 비밀번호를 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "LoginRequest[email=<hidden>, password=<hidden>]";
    }
}
