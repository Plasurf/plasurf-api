package com.plasurf.api.auth.service;

import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.LinkToken;
import com.plasurf.api.auth.entity.SourceAddress;
import com.plasurf.api.auth.repository.AccountRepository;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.common.web.MemberLocks;
import com.plasurf.api.infra.mail.EmailCodeDelivery;
import com.plasurf.api.infra.mail.EmailCodePurpose;
import com.plasurf.api.infra.mail.EmailSendResult;
import com.plasurf.api.infra.metrics.MemberMetrics;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 재설정 링크 요청의 응답 뒤 처리. 단계와 트랜잭션 경계는 EmailCodeIssuer와 같지만, 알릴 응답이 없어 보내지 않을 때도 그냥 끝난다.
 *
 * 근거: plasurf-docs design/api/authentication.md "비밀번호 설정 링크 요청", design/authentication.md "비밀번호 설정과 재설정",
 *       "이메일 확인과 발송" 2~4
 * 주의: 이메일, 토큰, 링크는 로그와 예외 메시지에 넣지 않는다(docs/code-guide.md "9. 로그").
 */
@Component
@RequiredArgsConstructor
class PasswordResetLinkIssuer {

    private final PasswordResetThrottle throttle;
    private final AccountRepository accountRepository;
    private final EmailVerificationRepository emailVerificationRepository;
    private final EmailCodeDigester digester;
    private final EmailCodeDelivery delivery;
    private final MemberLocks memberLocks;
    private final OAuthAddresses addresses;
    private final TransactionTemplate transaction;
    private final MemberMetrics metrics;
    private final Clock clock;

    /** 트랜잭션 밖에서 부른다. 안에서 부르면 메일을 기다리는 동안 잠금과 DB 연결을 쥔다. */
    @Transactional(propagation = Propagation.NEVER)
    void issue(String normalizedEmail, SourceAddress source) {
        if (!throttle.tryRecord(normalizedEmail, source)) {
            metrics.mailRateLimited(EmailCodePurpose.PASSWORD_RESET);
            return;
        }
        byte[] secret = LinkToken.newSecret();
        EmailVerification pending = transaction.execute(status -> register(normalizedEmail, secret));
        if (pending == null) {
            return;
        }
        UUID id = pending.getId();

        // 요청의 Host가 아니라 설정의 웹 주소로 만든다. 토큰은 접속 로그에 남지 않게 # 뒤에 둔다.
        String link = addresses.webBaseUrl() + "/password/reset#token=" + new LinkToken(id, secret).value();
        EmailSendResult result = delivery.deliver(EmailCodePurpose.PASSWORD_RESET, pending.getEmail(), link);
        transaction.executeWithoutResult(status -> emailVerificationRepository.findById(id).orElseThrow()
                .recordSendResult(result, clock.instant()));
        if (result == EmailSendResult.ACCEPTED) {
            transaction.executeWithoutResult(status -> activate(id, pending.getTargetId()));
        }
    }

    /**
     * 시각은 계정 행 잠금을 얻은 뒤에 읽는다. 먼저 읽으면 기다리는 동안 복구 마감이 지난 계정에 쓸 수 없는 링크를 보낸다.
     *
     * @return 발송 대상이 아니면 null
     */
    private EmailVerification register(String email, byte[] secret) {
        Account account = accountRepository.findByEmailForKeyShare(email).orElse(null);
        Instant now = clock.instant();
        if (account == null || !account.acceptsPasswordResetAt(now)) {
            return null;
        }
        return emailVerificationRepository.save(EmailVerification.pendingForPasswordReset(
                account.getId(), email, digester.digestLinkSecret(secret), now.plus(delivery.timeout())));
    }

    /** 발송하는 동안 마감이 지났거나 상태, 등록 이메일이 바뀔 수 있어 계정을 잠그고 다시 본다. */
    private void activate(UUID id, UUID accountId) {
        memberLocks.lockAccount(accountId);
        Instant now = clock.instant();
        EmailVerification link = emailVerificationRepository.findById(id).orElseThrow();
        Account account = accountRepository.findById(accountId).orElseThrow();
        if (account.acceptsPasswordResetAt(now) && account.isRegisteredEmail(link.getEmail())) {
            link.activatePasswordResetReplacing(emailVerificationRepository.findIssuedForPasswordReset(accountId), account, now);
        }
    }
}
