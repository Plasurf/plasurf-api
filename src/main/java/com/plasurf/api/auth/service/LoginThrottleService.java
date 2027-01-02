package com.plasurf.api.auth.service;

import com.plasurf.api.auth.entity.LoginThrottleScope;
import com.plasurf.api.auth.entity.SourceAddress;
import com.plasurf.api.auth.repository.LoginThrottleRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.infra.metrics.MemberMetrics;
import com.plasurf.api.infra.metrics.MemberMetrics.BlockScope;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 회원 로그인 실패 제한. 정규화 이메일(ACCOUNT)과 접속 출처(SOURCE)를 함께 본다. 없는 이메일도 같게 집계해 계정 존재가 드러나지 않게 한다.
 * 근거: plasurf-docs design/authentication.md "로그인 실패 제한"
 */
@Service
@RequiredArgsConstructor
public class LoginThrottleService {

    private final LoginThrottleDigester digester;
    private final LoginThrottleRepository repository;
    private final MemberMetrics metrics;

    /** 집계 행의 키. 원문 대신 HMAC만 들고 다닌다. */
    public record Keys(byte[] account, byte[] source) {

        @Override
        public String toString() {
            return "LoginThrottleService.Keys[<hidden>]";
        }
    }

    /** @param normalizedEmail EmailVerification.normalizeEmail을 거친 값(가입과 같은 정규화) */
    public Keys keysOf(String normalizedEmail, SourceAddress source) {
        return new Keys(digester.digest(normalizedEmail), digester.digest(source.value()));
    }

    /**
     * 비밀번호를 검증하기 전에 부른다. 하나라도 차단 중이면 429이고, Retry-After는 두 차단 종료 중 늦은 값까지다(초 올림은 GlobalExceptionHandler).
     * 차단 중인 시도는 집계하지 않으므로 여기서 끝나면 recordFailure를 부르지 않는다.
     */
    public void checkNotBlocked(Keys keys, Instant now) {
        repository.findBlockEnds(keys.account(), keys.source(), now).stream()
                .max(Comparator.naturalOrder())
                .ifPresent(end -> {
                    throw new ApiException(ErrorCode.LOGIN_RATE_LIMITED, Duration.between(now, end));
                });
    }

    /**
     * 두 행에 실패를 하나씩 더한다. 부르는 쪽은 이 트랜잭션이 커밋된 뒤에 401을 던진다(실패 기록이 오류 응답과 함께 롤백되지 않게).
     * 순서는 ACCOUNT → SOURCE로 늘 같다. 여러 요청이 같은 두 행을 다른 순서로 잠그면 교착된다.
     * 새 차단 지표는 커밋된 뒤에 센다. 롤백되면 차단도 없다.
     */
    @Transactional
    public void recordFailure(Keys keys, Instant now) {
        if (repository.recordFailure(LoginThrottleScope.ACCOUNT, keys.account(), now)) {
            countAfterCommit(BlockScope.ACCOUNT);
        }
        if (repository.recordFailure(LoginThrottleScope.SOURCE, keys.source(), now)) {
            countAfterCommit(BlockScope.SOURCE);
        }
    }

    private void countAfterCommit(BlockScope scope) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                metrics.loginBlocked(scope);
            }
        });
    }

    /**
     * 비밀번호를 검증하기 전에, 차단 확인과 같은 트랜잭션에서 부른다. 같은 이메일이나 같은 출처의 시도가 트랜잭션 끝까지 한 줄로 선다.
     * 순서는 ACCOUNT → SOURCE로 늘 같다(교착 방지). 출처를 먼저 잡고 이메일을 기다리는 요청이 없어 순환이 생기지 않는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockScopes(Keys keys) {
        repository.lock(LoginThrottleScope.ACCOUNT, keys.account());
        repository.lock(LoginThrottleScope.SOURCE, keys.source());
    }

    /** 로그인 성공. ACCOUNT만 지우고 SOURCE 집계는 유지한다(같은 절). 세션 발급과 함께 커밋해야 해서 MANDATORY다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void clearAccount(Keys keys) {
        repository.delete(LoginThrottleScope.ACCOUNT, keys.account());
    }
}
