package com.plasurf.api.auth.entity;

/** 근거: plasurf-docs design/api/openapi/member/signup.yaml SignupSession.signupMethod (email, social) */
public enum SignupMethod {
    EMAIL("email"),
    SOCIAL("social");

    private final String value;

    SignupMethod(String value) {
        this.value = value;
    }

    /** 응답에 쓰는 계약 값 */
    public String value() {
        return value;
    }
}
