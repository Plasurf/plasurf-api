package com.plasurf.api.auth.dto;

import java.time.Instant;

/** 가입 세션 시작 결과. token은 쿠키로만 내보내는 원문이라 toString에서 가린다 (docs/code-guide.md "9. 로그"). */
public record StartedSignupSession(String token, Instant expiresAt) {

    @Override
    public String toString() {
        return "StartedSignupSession[token=<hidden>, expiresAt=" + expiresAt + "]";
    }
}
