package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.IssuedLogin;
import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.SourceAddress;
import com.plasurf.api.auth.repository.AccountRepository;
import com.plasurf.api.auth.repository.PasswordCredentialRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 이메일과 비밀번호 로그인. 근거: plasurf-docs design/api/authentication.md "이메일과 비밀번호로 로그인", design/authentication.md "로그인 실패 제한"
 *
 * 순서: 차단 확인(비밀번호 검증 전) → 자격 증명 확인(Argon2id 한 번) → 실패면 기록을 커밋하고 401, 성공이면 ACCOUNT 초기화와 세션 발급을 한 트랜잭션에서.
 * 트랜잭션을 나눈 이유: 한 트랜잭션에서 401 예외를 던지면 실패 기록도 롤백된다. 비밀번호 검증 동안 DB 연결을 붙잡지 않는 이점도 있다.
 *   같은 빈 안의 @Transactional 메서드는 프록시를 거치지 않아 성공 트랜잭션은 TransactionTemplate으로 연다.
 * 범위: 탈퇴 예약 계정의 409 WITHDRAWAL_PENDING과 복구 쿠키는 탈퇴 기능과 함께 만든다(이슈 #35). 그때까지 ACTIVE가 아니면 모두 401이다.
 * 시각은 판단 직전에 Clock에서 읽는다. 잠금은 쓰지 않는다(새 세션만 만든다).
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

    /** 로그인으로 발급한 토큰과 기본 프로필. 토큰 원문은 IssuedLogin.toString이 가린다. */
    public record SignedIn(UUID profileId, IssuedLogin login) {
    }

    public SignedIn login(String rawEmail, String password, SourceAddress source) {
        String email = EmailVerification.normalizeEmail(rawEmail);
        LoginThrottleService.Keys keys = loginThrottleService.keysOf(email, source);
        loginThrottleService.checkNotBlocked(keys, clock.instant());

        Optional<Account> account = accountRepository.findByEmail(email);
        // 계정이나 비밀번호가 없어도 matches가 더미 해시로 같은 비용의 검증을 한다. 상태는 검증 뒤에 봐서 응답 시간이 같다.
        // matched가 참이면 해시가 있었으니 계정도 있다.
        String hash = account.flatMap(found -> passwordCredentialRepository.findPasswordHash(found.getId())).orElse(null);
        boolean matched = passwordHasher.matches(password, hash);
        if (!matched || !account.get().isActive()) {
            loginThrottleService.recordFailure(keys, clock.instant());
            throw new ApiException(ErrorCode.INVALID_CREDENTIALS);
        }
        UUID accountId = account.get().getId();
        return transactionTemplate.execute(status -> open(accountId, keys));
    }

    /**
     * 계정은 검증한 뒤에 상태가 바뀌었을 수 있어 세션을 만드는 이 트랜잭션에서 다시 읽는다(PR #32 답글: 쓰기 경로는 상태를 바꾸는 트랜잭션 안에서 다시 확인).
     * 그사이 ACTIVE가 아니게 됐으면 401이고 집계하지 않는다(비밀번호는 맞았다). 기본 프로필이 없으면 데이터가 깨진 것이라 500이다(갱신과 같다).
     */
    private SignedIn open(UUID accountId, LoginThrottleService.Keys keys) {
        Account account = accountRepository.findById(accountId).filter(Account::isActive)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_CREDENTIALS));
        loginThrottleService.clearAccount(keys);
        UUID profileId = accountRepository.findActiveDefaultProfileId(accountId)
                .orElseThrow(() -> new IllegalStateException("활성 계정에 활성 기본 프로필이 없다: accountId=" + accountId));
        return new SignedIn(profileId, memberSessionService.open(accountId, profileId, account.getAuthVersion(), clock.instant()));
    }
}
