package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.SignupSession;
import java.time.Instant;
import java.util.Comparator;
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
     * 한 시점에 읽은 이 세션의 코드 행(issued)에서 email, emailVerified, challenge를 함께 계산한다.
     * 가장 늦게 활성화된 행 하나만 본다. 이유: 행이 여럿 보여도 세 값이 늘 같은 코드에서 나오게 한다.
     *   새 코드 활성화가 이전 행을 무효화하므로 정상이면 행은 많아야 하나다(EmailVerificationRepository.findIssuedForSignup).
     * 근거: design/api/authentication.md "가입 진행 상태 조회" ("email은 확인 대기 중인 활성 코드나 가입에 사용할 수 있는 확인 결과의 주소",
     *       "challenge는 확인 대기 중인 활성 코드가 있을 때 { challengeId, expiresAt }, 그 외에는 null")
     */
    public static SignupStatusResponse of(SignupSession session, List<EmailVerification> issued, Instant now,
            List<ConsentDocumentResponse> requiredConsents) {
        Optional<EmailVerification> latest = issued.stream().max(Comparator.comparing(EmailVerification::getIssuedAt));
        Optional<EmailVerification> awaiting = latest.filter(verification -> verification.isAwaitingVerificationAt(now));
        Optional<EmailVerification> verified = latest.filter(EmailVerification::hasUsableVerification);
        return new SignupStatusResponse(
                session.getExpiresAt(),
                session.method().value(),
                awaiting.or(() -> verified).map(EmailVerification::getEmail).orElse(null),
                verified.isPresent(),
                awaiting.map(SignupChallengeResponse::from).orElse(null),
                requiredConsents);
    }
}
