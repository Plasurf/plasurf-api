package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.support.LogCheck;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("재설정 링크 요청 처리기")
class PasswordResetLinkQueueTest {

    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger ran = new AtomicInteger();

    @Test
    @DisplayName("스레드 2개와 대기열 200개가 차면 다음 작업은 부른 스레드에서도 실행하지 않고 버린다")
    void dropsWhenFull(CapturedOutput output) throws Exception {
        LogCheck logs = LogCheck.fromNow(output);
        PasswordResetLinkQueue queue = new PasswordResetLinkQueue(Duration.ofSeconds(5));
        CountDownLatch started = new CountDownLatch(2);
        for (int i = 0; i < 202; i++) {
            queue.submit(() -> block(started));
        }
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        queue.submit(ran::incrementAndGet);
        release.countDown();
        queue.close();

        assertThat(ran).hasValue(202);
        assertThat(queue.isIdle()).isTrue();
        logs.hasLines(1, "WARN", "버렸다");
    }

    @Test
    @DisplayName("작업의 예외는 종류만 로그에 남기고 다음 작업을 계속한다")
    void logsExceptionTypeOnly(CapturedOutput output) {
        LogCheck logs = LogCheck.fromNow(output);
        PasswordResetLinkQueue queue = new PasswordResetLinkQueue(Duration.ofSeconds(5));

        queue.submit(() -> {
            throw new IllegalStateException("member@example.com");
        });
        queue.submit(ran::incrementAndGet);
        queue.close();

        assertThat(ran).hasValue(1);
        logs.has("cause=java.lang.IllegalStateException").lacks("예외 메시지", "member@example.com");
    }

    @Test
    @DisplayName("종료할 때 제한 시간까지만 기다리고 남은 작업은 버린다")
    void stopsWaitingOnShutdown() throws Exception {
        PasswordResetLinkQueue queue = new PasswordResetLinkQueue(Duration.ofMillis(100));
        CountDownLatch started = new CountDownLatch(2);
        for (int i = 0; i < 3; i++) {
            queue.submit(() -> block(started));
        }
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        queue.close();

        // 실행 중이던 둘은 중단돼 끝나고, 대기하던 하나는 실행되지 않는다.
        assertThat(queue.isIdle()).isFalse();
        assertThat(ran.get()).isLessThanOrEqualTo(2);
    }

    private void block(CountDownLatch started) {
        started.countDown();
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        ran.incrementAndGet();
    }
}
