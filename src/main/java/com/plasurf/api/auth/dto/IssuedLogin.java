package com.plasurf.api.auth.dto;

import java.time.Instant;

/**
 * 회원 세션에서 발급한 Access JWT와 갱신 토큰 원문(로그인과 갱신). 갱신 토큰은 쿠키로만 내보낸다.
 * 근거: plasurf-docs design/api/authentication.md (Access JWT는 JSON, 갱신 토큰은 전용 쿠키)
 */
public record IssuedLogin(String accessToken, Instant accessExpiresAt, String refreshToken, Instant refreshExpiresAt) {

    /** 기본 toString은 토큰 원문을 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "IssuedLogin[accessExpiresAt=" + accessExpiresAt + ", refreshExpiresAt=" + refreshExpiresAt + "]";
    }
}
