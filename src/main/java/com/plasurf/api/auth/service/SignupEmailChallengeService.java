package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.EmailChallengeResponse;
import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.SignupSession;
import com.plasurf.api.auth.entity.VerificationCode;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.auth.repository.SignupSessionRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.infra.mail.EmailCodeDelivery;
import com.plasurf.api.infra.mail.EmailCodePurpose;
import com.plasurf.api.infra.metrics.MemberMetrics;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 가입 인증 코드 발송. 발송 순서와 트랜잭션 경계는 EmailCodeIssuer가 맡고, 여기서는 가입 세션과 한도를 확인한다.
 * 한도 확인과 PENDING 등록은 이메일 advisory lock 안에서, 활성화는 세션 행 잠금 안에서 한다.
 *
 * 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 1~4, design/api/authentication.md "가입 인증 코드 발송"
 * 주의: 이메일과 코드는 로그와 예외 메시지에 넣지 않는다 (docs/code-guide.md "9. 로그").
 */
@Service
@RequiredArgsConstructor
public class SignupEmailChallengeService {

    private final SignupSessionService signupSessionService;
    private final SignupSessionRepository signupSessionRepository;
    private final EmailVerificationRepository emailVerificationRepository;
    private final EmailCodeDigester digester;
    private final EmailCodeDelivery delivery;
    private final EmailCodeIssuer emailCodeIssuer;
    private final MemberMetrics metrics;
    private final Clock clock;

    /** 값을 돌려주는 이유: 응답의 challengeId와 만료 시각은 활성화한 행에만 있다. */
    public EmailChallengeResponse send(String token, String rawEmail) {
        String email = EmailVerification.normalizeEmail(rawEmail);
        return EmailChallengeResponse.from(emailCodeIssuer.issue(
                EmailCodePurpose.SIGNUP, code -> register(token, email, code), this::activate));
    }

    private EmailVerification register(String token, String email, VerificationCode code) {
        Instant now = clock.instant();
        SignupSession session = signupSessionService.findUsable(token, now);
        emailVerificationRepository.lockSignupEmail(lockKey(email));
        List<Instant> sendTimes = emailVerificationRepository.findSignupSendTimes(email, now.minus(EmailVerification.SEND_WINDOW));
        EmailVerification.retryAfter(sendTimes, now).ifPresent(wait -> {
            metrics.mailRateLimited(EmailCodePurpose.SIGNUP);
            throw new ApiException(ErrorCode.EMAIL_CHALLENGE_RATE_LIMITED, wait);
        });
        return emailVerificationRepository.save(EmailVerification.pendingForSignup(
                session.getId(), email, digester.digest(code), now.plus(delivery.timeout())));
    }

    /**
     * 더 나중에 요청된 코드가 이미 활성이면 활성화하지 않고 false를 돌려준다(늦게 온 결과가 최신 코드를 덮지 않게).
     * 발송하는 동안 세션이 만료, 소비, 삭제됐으면 401이다. 접수 기록은 앞 트랜잭션에서 이미 커밋돼 한도에 남는다(PR #20 리뷰).
     */
    private boolean activate(EmailVerification verification) {
        Optional<SignupSession> session = signupSessionRepository.lockById(verification.getTargetId());
        // 시각은 잠금을 얻은 뒤에 읽는다. 먼저 읽으면 잠금을 기다리는 동안 만료된 세션이 옛 시각으로 통과한다(PR #20 2차 리뷰).
        Instant now = clock.instant();
        session.filter(locked -> locked.isUsableAt(now))
                .orElseThrow(() -> new ApiException(ErrorCode.SIGNUP_SESSION_UNAVAILABLE));
        return verification.activateReplacing(emailVerificationRepository.findIssuedForSignup(verification.getTargetId()), now);
    }

    /**
     * advisory lock 키. 정규화 이메일의 SHA-256 앞 8바이트다. 다른 용도의 잠금과 겹치지 않게 용도 이름을 앞에 붙인다.
     * 해시가 겹쳐도 다른 이메일 둘이 서로 기다릴 뿐 결과는 틀리지 않는다.
     */
    private static long lockKey(String email) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(("email_verifications:SIGNUP:" + email).getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(hash).getLong();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256은 모든 JDK가 제공해야 한다", e);
        }
    }
}
