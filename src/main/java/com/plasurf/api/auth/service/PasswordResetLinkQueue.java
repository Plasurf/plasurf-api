package com.plasurf.api.auth.service;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 재설정 링크 요청을 응답 뒤에 처리하는 전용 스레드. 응답 시간으로 계정 존재가 드러나지 않게 요청 스레드에서는 실행하지 않는다.
 * 값은 모두 문서에 없어 정한 것이다.
 */
@Slf4j
@Component
public class PasswordResetLinkQueue {

    /** DB 연결 10개 중 로그인이 최대 4개를 쥐어 여기서는 2개까지만 쓴다. 메일을 기다리는 동안에는 연결을 쥐지 않는다. */
    static final int THREADS = 2;
    static final int CAPACITY = 200;
    /** Cloud Run은 종료 신호 10초 뒤 강제 종료한다. 버린 작업은 회원이 다시 요청하면 된다. */
    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(8);

    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(THREADS, THREADS, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(CAPACITY), Thread.ofPlatform().name("password-reset-link-", 1).factory());
    private final AtomicInteger unfinished = new AtomicInteger();
    private final Duration shutdownWait;

    @Autowired
    public PasswordResetLinkQueue() {
        this(SHUTDOWN_WAIT);
    }

    PasswordResetLinkQueue(Duration shutdownWait) {
        this.shutdownWait = shutdownWait;
    }

    /** 대기열이 차면 버린다. 부르는 쪽에는 알리지 않는다(응답은 늘 같아야 한다). */
    void submit(Runnable task) {
        unfinished.incrementAndGet();
        try {
            executor.execute(() -> run(task));
        } catch (RejectedExecutionException e) {
            unfinished.decrementAndGet();
            log.warn("재설정 링크 요청을 처리하지 못하고 버렸다: 대기열이 찼거나 종료 중");
        }
    }

    /** 받은 작업을 모두 끝냈는가. 테스트가 응답 뒤 작업을 기다릴 때 본다. */
    public boolean isIdle() {
        return unfinished.get() == 0;
    }

    private void run(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            // 예외 메시지에 이메일이나 SQL 값이 들어 있을 수 있어 종류만 남긴다.
            log.error("재설정 링크 요청 처리에 실패했다: cause={}", e.getClass().getName());
        } finally {
            unfinished.decrementAndGet();
        }
    }

    @PreDestroy
    void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(shutdownWait.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("재설정 링크 요청을 다 처리하지 못하고 종료한다: 대기 {}건을 버린다", executor.shutdownNow().size());
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
