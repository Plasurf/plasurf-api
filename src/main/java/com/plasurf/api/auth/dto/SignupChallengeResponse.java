package com.plasurf.api.auth.dto;

import java.time.Instant;
import java.util.UUID;

/** 확인 대기 중인 활성 코드. 인증 코드 발송 작업 전이라 아직 늘 null로 나간다. 근거: plasurf-docs design/api/openapi/member/components.yaml EmailChallenge */
public record SignupChallengeResponse(UUID challengeId, Instant expiresAt) {
}
