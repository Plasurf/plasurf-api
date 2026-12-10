package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.SignupEmailVerifiedResponse;
import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.SignupSession;
import com.plasurf.api.auth.entity.VerificationCode;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 가입 인증 코드 확인. 결과를 가입 세션과 이메일에 묶는다.
 *
 * 근거: plasurf-docs design/api/authentication.md "가입 인증 코드 확인", design/authentication.md "회원 가입과 동의",
 *       "이메일 확인과 발송" 5, design/api/README.md "이메일 코드 오류"
 * 주의: 이메일과 코드는 로그와 예외 메시지에 넣지 않는다 (docs/code-guide.md "9. 로그").
 */
@Service
@RequiredArgsConstructor
public class SignupEmailVerificationService {

    private final SignupSessionService signupSessionService;
    private final EmailVerificationRepository emailVerificationRepository;
    private final EmailCodeDigester digester;
    private final Clock clock;

    /**
     * noRollbackFor: 틀린 값의 failed_attempts 증가와 중복 이메일의 코드 무효화는 400, 409를 응답하면서도 커밋해야 한다.
     * 세션 행은 잠그지 않는다. 같은 트랜잭션에서 이미 읽은 세션을 다시 잠가도 Hibernate는 읽어 둔 객체를 그대로 돌려줘서 다시 확인하는 의미가 없다.
     *   새 코드 활성화와 겹치면 활성화가 이 행의 잠금을 기다렸다가 무효화하므로, 확인 결과는 새 코드 기준으로 무효가 된다.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public SignupEmailVerifiedResponse verify(String token, UUID challengeId, String code) {
        SignupSession session = signupSessionService.findUsable(token, clock.instant());
        EmailVerification verification = emailVerificationRepository.lockById(challengeId)
                .filter(found -> found.isForSignupSession(session.getId()))
                .orElseThrow(() -> new ApiException(ErrorCode.EMAIL_CHALLENGE_UNAVAILABLE));
        // 시각은 잠금을 얻은 뒤에 읽는다. 먼저 읽으면 잠금을 기다리는 동안 만료된 코드가 옛 시각으로 통과한다(PR #20 2차 리뷰와 같은 이유).
        Instant now = clock.instant();
        if (!session.isUsableAt(now)) {
            throw new ApiException(ErrorCode.SIGNUP_SESSION_UNAVAILABLE);
        }
        if (!verification.isAwaitingVerificationAt(now)) {
            throw new ApiException(ErrorCode.EMAIL_CHALLENGE_UNAVAILABLE);
        }
        if (!verification.matches(digester.digest(new VerificationCode(code)))) {
            verification.recordFailedAttempt();
            // 직접 정함(2026-12-10, C4 작업 지시): 10번째 틀림은 409다. 문서는 "다시 입력할 수 있는 코드가 틀리면 400,
            //   입력 횟수를 소진하면 409"인데, 10번째 실패 뒤에는 다시 입력할 수 없으므로 화면이 새 코드를 안내하게 한다.
            throw new ApiException(verification.isAwaitingVerificationAt(now)
                    ? ErrorCode.EMAIL_CODE_INVALID : ErrorCode.EMAIL_CHALLENGE_UNAVAILABLE);
        }
        if (emailVerificationRepository.existsAccountWithEmail(verification.getEmail())) {
            verification.invalidate(now);
            throw new ApiException(ErrorCode.SIGNUP_EMAIL_IN_USE);
        }
        verification.markVerified(now);
        return SignupEmailVerifiedResponse.of(verification.getEmail());
    }
}
