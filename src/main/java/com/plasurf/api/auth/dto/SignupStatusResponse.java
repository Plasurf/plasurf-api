package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.SignupSession;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 근거: plasurf-docs design/api/openapi/member/signup.yaml SignupSession. email과 challenge는 null이어도 필드가 있어야 한다(required).
 */
public record SignupStatusResponse(
        Instant expiresAt,
        String signupMethod,
        String email,
        boolean emailVerified,
        SignupChallengeResponse challenge,
        List<ConsentDocumentResponse> requiredConsents) {

    /**
     * email과 challenge는 확인을 기다리는 활성 코드가 있을 때만 채운다. emailVerified는 코드 확인 작업 전이라 늘 false다.
     * 근거: design/api/authentication.md "가입 진행 상태 조회" ("두 가입 방식 모두 email: null, emailVerified: false, challenge: null로 시작한다",
     *       "challenge는 확인 대기 중인 활성 코드가 있을 때 { challengeId, expiresAt }, 그 외에는 null")
     */
    public static SignupStatusResponse of(
            SignupSession session, Optional<EmailVerification> awaiting, List<ConsentDocumentResponse> requiredConsents) {
        return new SignupStatusResponse(
                session.getExpiresAt(),
                session.method().value(),
                awaiting.map(EmailVerification::getEmail).orElse(null),
                false,
                awaiting.map(SignupChallengeResponse::from).orElse(null),
                requiredConsents);
    }
}
