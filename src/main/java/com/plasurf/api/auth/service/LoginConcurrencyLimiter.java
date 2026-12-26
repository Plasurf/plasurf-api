package com.plasurf.api.auth.service;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * 한 인스턴스에서 동시에 처리하는 로그인 시도 수를 DB 연결을 얻기 전에 제한한다.
 *
 * 이유: 로그인은 같은 이메일과 출처의 advisory lock을 쥔 채 Argon2id 검증을 하고, 잠금을 기다리는 요청도 DB 연결을 붙잡는다.
 *   제한이 없으면 같은 출처에서 요청이 몰릴 때 연결 풀이 차서 로그인과 무관한 API까지 멈춘다(PR #39 리뷰).
 * 값: 동시 3개. 로그인 한 건이 DB 연결 하나를 쓰므로, 인스턴스당 연결 6개 중 3개를 다른 요청에 남긴다. Argon2id는 한 번에 19MiB라 3건이면 57MiB다.
 *   기다림은 2초까지다. 넘으면 로그인 시도 제한(429, Retry-After 1초)으로 돌려보낸다. 운영 지표를 보고 조정한다.
 * 근거: plasurf-docs design/authentication.md "로그인 실패 제한"(7923626, 동시 3건, 혼잡하면 429와 Retry-After 1, 실패로 세지 않음),
 *       infrastructure/postgresql.md "연결 풀과 예산"
 */
@Component
public class LoginConcurrencyLimiter {

    static final int MAX_CONCURRENT = 3;
    static final Duration MAX_WAIT = Duration.ofSeconds(2);

    private final Semaphore permits = new Semaphore(MAX_CONCURRENT, true);

    /** @return 자리를 얻었으면 true. true일 때만 release를 부른다. */
    public boolean tryAcquire() {
        try {
            return permits.tryAcquire(MAX_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public void release() {
        permits.release();
    }
}
