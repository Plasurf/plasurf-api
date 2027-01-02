package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.dto.SignupEmailVerificationRequest.StringTokenOnly;
import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 근거: plasurf-docs design/api/openapi/member/profiles.yaml checkUsername (username: string, required)
 * 형식은 여기서 검사하지 않는다. 형식 위반은 400이 아니라 200 available: false다(design/api/profiles.md "사용자명 사용 가능 여부 확인").
 * 문자열이 아닌 값(숫자, 배열, true)은 StringTokenOnly가 400 VALIDATION_FAILED로 막는다.
 */
public record UsernameCheckRequest(@NotNull @JsonDeserialize(using = StringTokenOnly.class) String username) {

    /** 기본 toString은 사용자명을 찍는다. 길이만 남긴다. */
    @Override
    public String toString() {
        return "UsernameCheckRequest[username.length=" + (username == null ? "null" : username.length()) + "]";
    }
}
