package com.plasurf.api.auth.dto;

/** 근거: plasurf-docs design/api/openapi/member/signup.yaml verifySignupCode 200 (emailVerified는 늘 true) */
public record SignupEmailVerifiedResponse(String email, boolean emailVerified) {

    public static SignupEmailVerifiedResponse of(String email) {
        return new SignupEmailVerifiedResponse(email, true);
    }
}
