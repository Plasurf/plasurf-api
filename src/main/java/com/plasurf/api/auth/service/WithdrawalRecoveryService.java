package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.WithdrawalStatusResponse;
import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.repository.AccountRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.token.WithdrawalRecoveryTokens;
import com.plasurf.api.common.web.MemberLocks;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 탈퇴 복구 상태 조회와 탈퇴 철회. 복구 토큰은 예약 중인 계정의 로그인이 발급한다(MemberLoginService).
 * 근거: plasurf-docs design/api/authentication.md "탈퇴 복구 상태 조회", "계정 탈퇴 철회", design/authentication.md "탈퇴 복구 인증"
 * 토큰을 쓸 수 없는 이유는 나누지 않고 모두 401 WITHDRAWAL_RECOVERY_UNAVAILABLE이다(문서).
 */
@Service
@RequiredArgsConstructor
public class WithdrawalRecoveryService {

    private final WithdrawalRecoveryTokens withdrawalRecoveryTokens;
    private final AccountRepository accountRepository;
    private final MemberSessionService memberSessionService;
    private final MemberLocks memberLocks;
    private final Clock clock;

    /** 바꾸는 것이 없어 잠그지 않는다. 확인 직후 상태가 바뀌어도 철회가 다시 확인한다. */
    @Transactional(readOnly = true)
    public WithdrawalStatusResponse findStatus(String token) {
        Instant now = clock.instant();
        WithdrawalRecoveryTokens.Verified verified = verify(token, now);
        Account account = accountRepository.findById(verified.accountId()).orElseThrow(WithdrawalRecoveryService::unavailable);
        requireRecoverable(account, verified, now);
        return new WithdrawalStatusResponse(account.getPurgeAfter());
    }

    /**
     * 계정을 ACTIVE로 되돌리고 기본 프로필로 새 세션을 연다. 한 트랜잭션이다(문서).
     *
     * 순서: 토큰 확인(위조 토큰이 계정 행을 잠그지 못하게 먼저) → 계정 행 잠금 → 시각 → 토큰 만료, 인증 버전, 상태, 복구 마감 다시 확인.
     *   시각을 잠금 뒤에 읽는 이유: 앞 요청을 기다리는 사이 마감이 지날 수 있다. 계정도 잠근 뒤에 처음 읽어 앞 요청이 커밋한 값을 본다.
     *   같은 토큰의 두 요청은 잠금에서 한 줄로 서고, 뒤 요청은 ACTIVE를 읽어 401이다. 비밀번호 재설정이 먼저면 인증 버전이 달라 401이다.
     * 잠금이 lockAccount인 이유: 폐기할 세션이 없어 로그인을 막을 필요가 없다. 겹친 로그인이 옛 상태를 읽고 복구 토큰을 받아도 철회 뒤에는 쓸 수 없다.
     * 값을 돌려주는 이유: 토큰 원문은 DB에 없어서 여기서 돌려주지 않으면 응답과 쿠키에 실을 방법이 없다.
     */
    @Transactional
    public MemberLoginService.SignedIn recover(String token) {
        WithdrawalRecoveryTokens.Verified verified = verify(token, clock.instant());
        memberLocks.lockAccount(verified.accountId());
        Account account = accountRepository.findById(verified.accountId()).orElseThrow(WithdrawalRecoveryService::unavailable);
        Instant now = clock.instant();
        requireRecoverable(account, verified, now);

        account.cancelWithdrawal(now);
        // 예약은 프로필 상태를 바꾸지 않는다(data-lifecycle.md "계정 탈퇴와 복구"). 기본 프로필이 없으면 데이터가 깨진 것이라 500이다(로그인과 같다).
        UUID profileId = accountRepository.findActiveDefaultProfileId(account.getId())
                .orElseThrow(() -> new IllegalStateException("복구할 계정에 활성 기본 프로필이 없다: accountId=" + account.getId()));
        return new MemberLoginService.SignedIn(profileId, memberSessionService.open(account.getId(), profileId, account.getAuthVersion(), now));
    }

    private WithdrawalRecoveryTokens.Verified verify(String token, Instant now) {
        return withdrawalRecoveryTokens.verify(token, now).orElseThrow(WithdrawalRecoveryService::unavailable);
    }

    private static void requireRecoverable(Account account, WithdrawalRecoveryTokens.Verified token, Instant now) {
        if (token.isExpiredAt(now) || account.getAuthVersion() != token.authVersion() || !account.isRecoverableAt(now)) {
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.WITHDRAWAL_RECOVERY_UNAVAILABLE);
    }
}
