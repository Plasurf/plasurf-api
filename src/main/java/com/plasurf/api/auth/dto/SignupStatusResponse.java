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
     * email은 확인을 기다리는 활성 코드나 가입에 쓸 수 있는 확인 결과의 주소, challenge는 활성 코드가 있을 때만 채운다.
     * 새 코드를 활성화하면 이전 확인 결과를 무효화하므로 둘이 함께 있을 수 없다(EmailVerificationRepository.findVerifiedForSignup).
     * 근거: design/api/authentication.md "가입 진행 상태 조회" ("email은 확인 대기 중인 활성 코드나 가입에 사용할 수 있는 확인 결과의 주소",
     *       "challenge는 확인 대기 중인 활성 코드가 있을 때 { challengeId, expiresAt }, 그 외에는 null")
     */
    public static SignupStatusResponse of(SignupSession session, Optional<EmailVerification> awaiting,
            Optional<EmailVerification> verified, List<ConsentDocumentResponse> requiredConsents) {
        return new SignupStatusResponse(
                session.getExpiresAt(),
                session.method().value(),
                awaiting.or(() -> verified).map(EmailVerification::getEmail).orElse(null),
                verified.isPresent(),
                awaiting.map(SignupChallengeResponse::from).orElse(null),
                requiredConsents);
    }
}
