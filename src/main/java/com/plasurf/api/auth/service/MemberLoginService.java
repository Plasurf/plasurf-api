package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.IssuedLogin;
import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.SourceAddress;
import com.plasurf.api.auth.repository.AccountRepository;
import com.plasurf.api.auth.repository.PasswordCredentialRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.token.WithdrawalRecoveryTokens;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 이메일과 비밀번호 로그인. 근거: plasurf-docs design/api/authentication.md "이메일과 비밀번호로 로그인", design/authentication.md "로그인 실패 제한"
 *
 * 순서: 한 트랜잭션 안에서 이메일과 출처 잠금 → 차단 확인(비밀번호 검증 전) → 계정 행 FOR KEY SHARE → 자격 증명 확인(Argon2id 한 번)
 *   → 실패면 기록, 성공이면 ACCOUNT 초기화와 세션 발급. 복구할 수 있는 탈퇴 예약 계정이면 ACCOUNT만 초기화하고 세션 대신 복구 토큰을 발급한다.
 *   계정 행 잠금 이유: 비밀번호 재설정(PasswordResetService)은 계정 행을 FOR UPDATE로 잠그고 그때 열린 세션을 모두 폐기한다. 로그인이 계정을 잠그지 않으면
 *   옛 해시로 검증한 뒤 세션을 넣기 전에 재설정이 커밋될 때 그 세션이 폐기 대상에서 빠져 살아남는다(PR #91 자동 리뷰 1회차).
 *   잠그면 재설정이 먼저일 때 로그인은 커밋된 새 해시로 검증하고, 로그인이 먼저일 때 재설정은 이 세션까지 폐기한다.
 *   게시글 작성과 프로필 삭제 같은 다른 쓰기(MemberLocks.lockAccount)는 기다리지 않는다(이슈 #92).
 *   해시, 계정 상태, 세션에 넣는 auth_version을 모두 이 잠금 뒤에 읽는다. 잠금 순서는 집계 잠금 → 계정이다. 계정을 먼저 잠그는 쓰기는
 *   집계 행을 잠그지 않아 고리가 생기지 않는다.
 *   잠금 이유: 잠그지 않으면 같은 키의 동시 요청이 앞 실패가 커밋되기 전에 모두 차단 확인을 통과해 검증 비용이 제한되지 않는다(PR #39 리뷰).
 *   같은 키의 시도는 앞 시도의 커밋을 기다린 뒤 차단을 확인하므로, 동시에 와도 검증은 차단 기준 횟수까지만 일어난다.
 * 401은 트랜잭션이 커밋된 뒤에 던진다. 안에서 던지면 실패 기록도 롤백된다. 409도 같은 이유로 예외가 아니라 결과(RecoveryRequired)로 돌려준다.
 * 대가: 잠금을 쥔 채 Argon2id 검증(수십 ms)을 하므로 그동안 DB 연결 하나를 붙잡는다. 같은 출처의 동시 로그인도 한 줄로 선다.
 *   그래서 트랜잭션(DB 연결)을 열기 전에 LoginConcurrencyLimiter로 인스턴스당 동시 로그인 수를 제한한다.
 * 탈퇴 예약 여부는 비밀번호가 맞을 때만 드러난다. 틀리면 상태를 보지 않고 다른 실패와 같은 길로 끝난다.
 * 시각은 잠금을 얻은 뒤에 Clock에서 읽는다(앞 시도를 기다린 시간만큼 늦을 수 있어서).
 */
@Service
@RequiredArgsConstructor
public class MemberLoginService {

    private final LoginThrottleService loginThrottleService;
    private final AccountRepository accountRepository;
    private final PasswordCredentialRepository passwordCredentialRepository;
    private final PasswordHasher passwordHasher;
    private final MemberSessionService memberSessionService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final LoginConcurrencyLimiter concurrencyLimiter;
    private final WithdrawalRecoveryTokens withdrawalRecoveryTokens;

    /** 동시 처리 자리를 기다리다 넘친 요청의 Retry-After. 차단이 아니라 순간 혼잡이라 짧게 둔다. */
    private static final Duration BUSY_RETRY_AFTER = Duration.ofSeconds(1);

    /** 자격 증명이 맞은 로그인의 결과 */
    public sealed interface Result permits SignedIn, RecoveryRequired {
    }

    /** 로그인으로 발급한 토큰과 기본 프로필. 토큰 원문은 IssuedLogin.toString이 가린다. */
    public record SignedIn(UUID profileId, IssuedLogin login) implements Result {
    }

    /** 탈퇴 예약 중이라 세션 대신 복구 토큰을 발급했다. 근거: design/api/authentication.md "이메일과 비밀번호로 로그인"(탈퇴 예약 중) */
    public record RecoveryRequired(WithdrawalRecoveryTokens.Issued token) implements Result {
    }

    public Result login(String rawEmail, String password, SourceAddress source) {
        String email = EmailVerification.normalizeEmail(rawEmail);
        LoginThrottleService.Keys keys = loginThrottleService.keysOf(email, source);
        if (!concurrencyLimiter.tryAcquire()) {
            throw new ApiException(ErrorCode.LOGIN_RATE_LIMITED, BUSY_RETRY_AFTER);
        }
        Result result;
        try {
            result = transactionTemplate.execute(status -> attempt(email, password, keys));
        } finally {
            concurrencyLimiter.release();
        }
        if (result == null) {
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS);
        }
        return result;
    }

    /** @return 실패면 null. 실패 기록은 이 트랜잭션과 함께 커밋된다. 차단이면 429 예외로 끝나 아무것도 쓰지 않는다. */
    private Result attempt(String email, String password, LoginThrottleService.Keys keys) {
        loginThrottleService.lockScopes(keys);
        Instant now = clock.instant();
        loginThrottleService.checkNotBlocked(keys, now);
        Optional<Account> account = accountRepository.findByEmailForKeyShare(email);
        // 계정이나 비밀번호가 없어도 matches가 더미 해시로 같은 비용의 검증을 한다. 상태는 검증 뒤에 봐서 응답 시간이 같다.
        // matched가 참이면 해시가 있었으니 계정도 있다.
        String hash = account.flatMap(found -> passwordCredentialRepository.findPasswordHash(found.getId())).orElse(null);
        boolean matched = passwordHasher.matches(password, hash);
        if (matched && account.get().isActive()) {
            return open(account.get(), keys, now);
        }
        // 마감은 계정 행을 기다리고 비밀번호를 검증한 뒤의 시각으로 본다. now로 보면 그사이 마감이 지나도 409가 된다.
        Instant verifiedAt = clock.instant();
        if (matched && account.get().isRecoverableAt(verifiedAt)) {
            return requireRecovery(account.get(), keys, verifiedAt);
        }
        loginThrottleService.recordFailure(keys, now);
        return null;
    }

    /** 계정은 검증 전에 이 트랜잭션 안에서 읽었다(PR #32 답글: 쓰기 경로는 상태를 바꾸는 트랜잭션 안에서 확인). 기본 프로필이 없으면 데이터가 깨진 것이라 500이다(갱신과 같다). */
    private SignedIn open(Account account, LoginThrottleService.Keys keys, Instant now) {
        loginThrottleService.clearAccount(keys);
        UUID profileId = accountRepository.findActiveDefaultProfileId(account.getId())
                .orElseThrow(() -> new IllegalStateException("활성 계정에 활성 기본 프로필이 없다: accountId=" + account.getId()));
        return new SignedIn(profileId, memberSessionService.open(account.getId(), profileId, account.getAuthVersion(), now));
    }

    /** 실패 집계는 로그인 성공과 같이 처리한다. 근거: design/authentication.md "로그인 실패 제한"(92358c8) */
    private RecoveryRequired requireRecovery(Account account, LoginThrottleService.Keys keys, Instant now) {
        loginThrottleService.clearAccount(keys);
        return new RecoveryRequired(withdrawalRecoveryTokens.issue(account.getId(), account.getAuthVersion(), now, account.getPurgeAfter()));
    }
}
