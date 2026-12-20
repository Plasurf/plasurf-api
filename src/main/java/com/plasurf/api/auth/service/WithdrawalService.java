package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.WithdrawalRequest;
import com.plasurf.api.auth.dto.WithdrawalStatusResponse;
import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.MemberSession;
import com.plasurf.api.auth.entity.VerificationCode;
import com.plasurf.api.auth.repository.AccountRepository;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberPrincipal;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 계정 탈퇴 예약. 코드 소비, 계정 전환, 모든 세션과 토큰 폐기를 한 트랜잭션으로 묶는다. 철회는 WithdrawalRecoveryService가 한다.
 * 다른 회원의 조회에서 숨기는 일은 여기서 하지 않는다. 조회가 계정 상태를 본다(VisibleProfileSql).
 *
 * 근거: plasurf-docs design/api/authentication.md "계정 탈퇴 예약", design/data-lifecycle.md "계정 탈퇴와 복구"
 * 잠금 순서: 계정(로그인도 막는 잠금) → 현재 세션 → 코드 → 나머지 세션(id 순) → 갱신 토큰(id 순). 계정 → 코드 → 세션 순인 비밀번호 재설정과는
 *   계정에서 한 줄로 서고, 갱신과 로그아웃은 계정을 잠그지 않고 세션 하나 → 토큰 순으로 잠가 고리가 생기지 않는다.
 * 주의: 이메일과 코드는 로그와 예외 메시지에 넣지 않는다 (docs/code-guide.md "9. 로그").
 */
@Service
@RequiredArgsConstructor
public class WithdrawalService {

    private final MemberSessionGuard memberSessionGuard;
    private final AccountRepository accountRepository;
    private final EmailVerificationRepository emailVerificationRepository;
    private final AccountAccessRevoker accountAccessRevoker;
    private final EmailCodeDigester digester;
    private final TransactionTemplate transaction;
    private final Clock clock;

    /** 거절 이유가 있으면 예약하지 않았고, 없으면 recoveryDeadline까지 철회할 수 있다. */
    private record Outcome(ErrorCode rejection, Instant recoveryDeadline) {
    }

    /**
     * 틀린 코드만 값으로 받아 커밋한 뒤 던진다. 틀린 횟수는 남아야 하기 때문이다. 나머지 예외는 모두 롤백된다(ProfileDeletionService.delete와 같다).
     * 값을 돌려주는 이유: 예약하면 세션이 모두 폐기돼 마감 시각을 다시 조회할 수 없다.
     *
     * @throws ApiException 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE, 400 EMAIL_CODE_INVALID, 409 EMAIL_CHALLENGE_UNAVAILABLE
     */
    public WithdrawalStatusResponse schedule(MemberPrincipal member, WithdrawalRequest request) {
        Outcome outcome = transaction.execute(status -> scheduleIfConfirmed(member, request));
        if (outcome.rejection() != null) {
            throw new ApiException(outcome.rejection());
        }
        return new WithdrawalStatusResponse(outcome.recoveryDeadline());
    }

    private Outcome scheduleIfConfirmed(MemberPrincipal member, WithdrawalRequest request) {
        UUID accountId = member.accountId();
        MemberSession session = memberSessionGuard.lockAgainstLogin(member).session();
        Account account = accountRepository.findById(accountId).orElseThrow();
        Optional<EmailVerification> found = emailVerificationRepository.lockForWithdrawal(request.challengeId(), accountId, member.sessionId());
        AccountAccessRevoker.LockedAccess access = accountAccessRevoker.lock(accountId);

        // 기다릴 수 있는 문장은 모두 이 앞에 둔다. 잠금을 기다리는 동안 세션이나 코드가 만료됐을 수 있어 이 시각 하나로 판정하고 저장한다.
        Instant now = clock.instant();
        memberSessionGuard.requireUsable(session, now);
        // 발급 뒤 등록 이메일이 바뀌었으면 그 코드는 지금 주소의 확인이 아니다(design/authentication.md "이메일 확인과 발송": 사용 시 등록 이메일 확인).
        EmailVerification verification = found.filter(code -> account.isRegisteredEmail(code.getEmail()))
                .orElseThrow(() -> new ApiException(ErrorCode.EMAIL_CHALLENGE_UNAVAILABLE));
        Optional<ErrorCode> rejection = verification.submit(digester.digest(new VerificationCode(request.code())), now);
        if (rejection.isPresent()) {
            return new Outcome(rejection.get(), null);
        }

        verification.markVerified(now);
        verification.consume(now);
        account.scheduleWithdrawal(now);
        access.revokeAll(account, MemberSession.RevokeReason.WITHDRAWAL, now);
        return new Outcome(null, account.getPurgeAfter());
    }
}
