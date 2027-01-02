package com.plasurf.api.auth.dto;

import java.time.Instant;
import java.util.UUID;

/** 근거: plasurf-docs design/api/openapi/member/signup.yaml SignupResult (AccessSession { accessToken, expiresAt, profileId } + accountId) */
public record SignupResult(UUID accountId, UUID profileId, String accessToken, Instant expiresAt) {

    public static SignupResult of(CreatedAccount created) {
        return new SignupResult(created.accountId(), created.profileId(), created.login().accessToken(), created.login().accessExpiresAt());
    }

    /** 기본 toString은 토큰 원문을 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "SignupResult[accountId=" + accountId + ", profileId=" + profileId + ", expiresAt=" + expiresAt + "]";
    }
}
