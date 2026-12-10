package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.entity.EmailVerification;
import java.time.Instant;
import java.util.UUID;

/** 확인 대기 중인 활성 코드. 근거: plasurf-docs design/api/openapi/member/components.yaml EmailChallenge */
public record SignupChallengeResponse(UUID challengeId, Instant expiresAt) {

    public static SignupChallengeResponse from(EmailVerification verification) {
        return new SignupChallengeResponse(verification.getId(), verification.getExpiresAt());
    }
}
