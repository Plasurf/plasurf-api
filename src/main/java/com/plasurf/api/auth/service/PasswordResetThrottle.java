package com.plasurf.api.auth.service;

import com.plasurf.api.auth.entity.PasswordResetScope;
import com.plasurf.api.auth.entity.SourceAddress;
import com.plasurf.api.auth.repository.PasswordResetRequestRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 재설정 링크 요청 한도. 없는 이메일도 똑같이 센다.
 * 근거: plasurf-docs design/authentication.md "비밀번호 재설정 요청 한도"
 */
@Component
@RequiredArgsConstructor
public class PasswordResetThrottle {

    private final PasswordResetRequestDigester digester;
    private final PasswordResetRequestRepository repository;
    private final Clock clock;

    /**
     * 확인하고 통과한 범위에 기록한다. 값을 돌려주는 이유: 확인과 기록이 잠금 안의 한 동작이라 나눌 수 없다.
     * 순서는 늘 출처 → 이메일이다(교착 방지). 이메일에서 막혀도 예외 없이 끝나 출처 기록은 커밋된다(문서).
     * 시각은 출처 잠금을 얻은 뒤 한 번 읽는다. 먼저 읽으면 잠금을 기다리는 동안 지난 시각으로 세게 된다.
     *
     * @param normalizedEmail EmailVerification.normalizeEmail을 거친 값
     * @return 두 한도를 모두 통과했으면 true
     */
    @Transactional
    public boolean tryRecord(String normalizedEmail, SourceAddress source) {
        byte[] sourceKey = digester.digest(PasswordResetScope.SOURCE, source.value());
        repository.lock(PasswordResetScope.SOURCE, sourceKey);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        return tryRecord(PasswordResetScope.SOURCE, sourceKey, now) && tryRecordEmail(normalizedEmail, now);
    }

    private boolean tryRecordEmail(String normalizedEmail, Instant now) {
        byte[] emailKey = digester.digest(PasswordResetScope.EMAIL, normalizedEmail);
        repository.lock(PasswordResetScope.EMAIL, emailKey);
        return tryRecord(PasswordResetScope.EMAIL, emailKey, now);
    }

    /** 막힌 범위에는 기록하지 않는다. 그래야 거절된 요청이 다시 쓸 수 있는 시각을 미루지 않는다. */
    private boolean tryRecord(PasswordResetScope scope, byte[] scopeKey, Instant now) {
        if (repository.count(scope, scopeKey, now) >= scope.getLimit()) {
            return false;
        }
        repository.insert(scope, scopeKey, now);
        return true;
    }
}
