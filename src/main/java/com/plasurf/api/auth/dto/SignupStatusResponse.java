package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.entity.SignupSession;
import java.time.Instant;
import java.util.List;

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
     * email, emailVerified, challenge는 문서의 시작 값(null, false, null)으로 둔다.
     * 이유: 인증 코드 기능 전이라 시작 값에서 바뀔 경로가 없다. 인증 코드 발송과 확인 작업이 이 값을 채운다(#17).
     * 근거: design/api/authentication.md "가입 진행 상태 조회" ("두 가입 방식 모두 email: null, emailVerified: false, challenge: null로 시작한다")
     */
    public static SignupStatusResponse beforeEmailVerification(SignupSession session, List<ConsentDocumentResponse> requiredConsents) {
        return new SignupStatusResponse(session.getExpiresAt(), session.method().value(), null, false, null, requiredConsents);
    }
}
