package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.EmailChallengeResponse;
import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.VerificationCode;
import com.plasurf.api.auth.repository.AccountRepository;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.infra.mail.EmailCodeDelivery;
import com.plasurf.api.infra.mail.EmailCodePurpose;
import com.plasurf.api.infra.metrics.MemberMetrics;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 계정 탈퇴 예약 코드 발송. 발송 순서와 트랜잭션 경계는 EmailCodeIssuer가 맡고, 여기서는 계정, 세션과 한도를 확인한다.
 * 폐기할 것이 없어 계정은 로그인을 막지 않는 잠금(MemberSessionGuard.lock)으로 잠근다.
 *
 * 근거: plasurf-docs design/api/authentication.md "계정 탈퇴 예약 코드 발송", design/authentication.md "이메일 확인과 발송" 1~4,
 *       policies/product-policy.md "이메일 본인 확인"
 * 주의: 이메일과 코드는 로그와 예외 메시지에 넣지 않는다 (docs/code-guide.md "9. 로그").
 */
@Service
@RequiredArgsConstructor
public class WithdrawalChallengeService {

    private final MemberSessionGuard memberSessionGuard;
    private final AccountRepository accountRepository;
    private final EmailVerificationRepository emailVerificationRepository;
    private final EmailCodeDigester digester;
    private final EmailCodeDelivery delivery;
    private final EmailCodeIssuer emailCodeIssuer;
    private final MemberMetrics metrics;

    /**
     * 값을 돌려주는 이유: 응답의 challengeId와 만료 시각은 활성화한 행에만 있다.
     *
     * @throws ApiException 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE(토큰 프로필이 삭제됨), 429 EMAIL_CHALLENGE_RATE_LIMITED,
     *         503 EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE
     */
    public EmailChallengeResponse send(MemberPrincipal member) {
        return EmailChallengeResponse.from(emailCodeIssuer.issue(EmailCodePurpose.WITHDRAWAL_REQUEST,
                code -> register(member, code), verification -> activate(member, verification)));
    }

    private EmailVerification register(MemberPrincipal member, VerificationCode code) {
        Instant now = memberSessionGuard.lock(member).checkedAt();
        List<Instant> sendTimes = emailVerificationRepository.findWithdrawalSendTimes(
                member.accountId(), now.minus(EmailVerification.SEND_WINDOW));
        EmailVerification.retryAfter(sendTimes, now).ifPresent(wait -> {
            metrics.mailRateLimited(EmailCodePurpose.WITHDRAWAL_REQUEST);
            throw new ApiException(ErrorCode.EMAIL_CHALLENGE_RATE_LIMITED, wait);
        });
        Account account = accountRepository.findById(member.accountId()).orElseThrow();
        return emailVerificationRepository.save(EmailVerification.pendingForWithdrawal(
                member.accountId(), member.sessionId(), account.getEmail(), digester.digest(code), now.plus(delivery.timeout())));
    }

    /**
     * 발송하는 동안 로그아웃했거나 탈퇴가 예약됐으면 활성화하지 않고 요청 처음과 같은 오류(401)로 답한다.
     * 접수 기록은 앞 트랜잭션에서 이미 커밋돼 한도에 남는다.
     */
    private boolean activate(MemberPrincipal member, EmailVerification verification) {
        Instant now = memberSessionGuard.lock(member).checkedAt();
        return verification.activateReplacing(
                emailVerificationRepository.findIssuedForWithdrawal(member.accountId(), member.sessionId()), now);
    }
}
