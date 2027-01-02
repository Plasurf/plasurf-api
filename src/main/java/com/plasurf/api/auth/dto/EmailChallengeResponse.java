package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.entity.EmailVerification;
import java.time.Instant;
import java.util.UUID;

/** 확인 대기 중인 활성 코드. 근거: plasurf-docs design/api/openapi/member/components.yaml EmailChallenge */
public record EmailChallengeResponse(UUID challengeId, Instant expiresAt) {

    public static EmailChallengeResponse from(EmailVerification verification) {
        return new EmailChallengeResponse(verification.getId(), verification.getExpiresAt());
    }
}
