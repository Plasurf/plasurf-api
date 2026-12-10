package com.plasurf.api.auth.dto;

import java.time.Instant;
import java.util.UUID;

/** 근거: plasurf-docs design/api/openapi/member/components.yaml AccessSession { accessToken, expiresAt, profileId } */
public record AccessSessionResponse(String accessToken, Instant expiresAt, UUID profileId) {

    public static AccessSessionResponse of(RefreshedSession refreshed) {
        return new AccessSessionResponse(refreshed.login().accessToken(), refreshed.login().accessExpiresAt(), refreshed.profileId());
    }

    /** 기본 toString은 토큰 원문을 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "AccessSessionResponse[expiresAt=" + expiresAt + ", profileId=" + profileId + "]";
    }
}
