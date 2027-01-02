package com.plasurf.api.infra.mail;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.infra.metrics.MemberMetrics;
import com.plasurf.api.support.Counters;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/authentication.md "이메일 확인과 발송" 2, 3 */
@DisplayName("메일 발송 제한 시간")
class EmailCodeDeliveryTest {

    private static final Duration TIMEOUT = Duration.ofMillis(200);

    private final MeterRegistry registry = new SimpleMeterRegistry();

    @Test
    @DisplayName("가짜 발송기는 접수로 답하고 받은 코드를 남긴다")
    void inMemoryAccepts() {
        InMemoryEmailCodeSender sender = new InMemoryEmailCodeSender();

        EmailSendResult result = delivery(sender).deliver("a@example.com", "000123");

        assertThat(result).isEqualTo(EmailSendResult.ACCEPTED);
        assertThat(sender.sent()).containsExactly(new InMemoryEmailCodeSender.SentCode("a@example.com", "000123"));
    }

    /** 리뷰 지적(PR #20): 오래 띄운 로컬 서버에서 받은 코드가 끝없이 쌓이지 않게 한다. */
    @Test
    @DisplayName("가짜 발송기는 최근 100건만 남긴다")
    void inMemoryKeepsRecent() {
        InMemoryEmailCodeSender sender = new InMemoryEmailCodeSender();

        for (int i = 0; i <= 100; i++) {
            sender.send("a" + i + "@example.com", "000000");
        }

        assertThat(sender.sent()).hasSize(100);
        assertThat(sender.sent().getFirst().email()).isEqualTo("a1@example.com");
        assertThat(sender.sent().getLast().email()).isEqualTo("a100@example.com");
    }

    @Test
    @DisplayName("제한 시간 안에 답이 없으면 접수 미확인이다")
    void timesOut() {
        EmailCodeSender slow = (email, code) -> {
            try {
                Thread.sleep(Duration.ofSeconds(5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return EmailSendResult.ACCEPTED;
        };

        assertThat(delivery(slow).deliver("a@example.com", "000123")).isEqualTo(EmailSendResult.UNCONFIRMED);
    }

    @Test
    @DisplayName("발송기가 예외를 던지면 실패다")
    void failsOnException() {
        EmailCodeSender broken = (email, code) -> {
            throw new IllegalStateException("연결 실패");
        };

        assertThat(delivery(broken).deliver("a@example.com", "000123")).isEqualTo(EmailSendResult.FAILED);
    }

    @Test
    @DisplayName("용도를 나누지 않는 발송기는 프로필 삭제 코드를 가입 코드로 보내지 않고 실패한다")
    void refusesUnknownPurpose() {
        List<String> sent = new ArrayList<>();
        EmailCodeSender signupOnly = (email, code) -> {
            sent.add(code);
            return EmailSendResult.ACCEPTED;
        };

        EmailSendResult result = delivery(signupOnly)
                .deliver(EmailCodePurpose.PROFILE_DELETE, "a@example.com", "000123");

        assertThat(result).isEqualTo(EmailSendResult.FAILED);
        assertThat(sent).isEmpty();
    }

    @Test
    @DisplayName("발송기를 고르지 않았으면 실패다")
    void failsWithoutSender() {
        assertThat(delivery(null).deliver("a@example.com", "000123")).isEqualTo(EmailSendResult.FAILED);
    }

    @Test
    @DisplayName("접수, 실패, 시간 초과, 인터럽트, 발송기 없음을 용도와 결과마다 한 번씩 센다")
    void countsEveryOutcomeOnce() {
        EmailCodeSender accepted = (email, code) -> EmailSendResult.ACCEPTED;
        EmailCodeSender unconfirmed = (email, code) -> EmailSendResult.UNCONFIRMED;
        EmailCodeSender broken = (email, code) -> {
            throw new IllegalStateException("연결 실패");
        };
        EmailCodeSender stuck = (email, code) -> {
            try {
                Thread.sleep(Duration.ofSeconds(5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return EmailSendResult.ACCEPTED;
        };

        delivery(accepted).deliver("a@example.com", "000123");
        delivery(unconfirmed).deliver("a@example.com", "000123");
        delivery(broken).deliver("a@example.com", "000123");
        delivery(null).deliver("a@example.com", "000123");
        delivery(stuck).deliver("a@example.com", "000123");
        Thread.currentThread().interrupt();
        try {
            delivery(stuck).deliver("a@example.com", "000123");
        } finally {
            Thread.interrupted();
        }

        assertThat(sends("ACCEPTED")).isEqualTo(1);
        assertThat(sends("FAILED")).isEqualTo(2);
        assertThat(sends("UNCONFIRMED")).isEqualTo(3);
        assertThat(registry.get("plasurf.mail.sends").counters()).extracting(Counter::count)
                .satisfies(counts -> assertThat(counts.stream().mapToDouble(Double::doubleValue).sum()).isEqualTo(6));
    }

    private EmailCodeDelivery delivery(EmailCodeSender sender) {
        return new EmailCodeDelivery(Optional.ofNullable(sender), TIMEOUT, new MemberMetrics(registry));
    }

    private double sends(String result) {
        return Counters.value(registry, "plasurf.mail.sends", "realm", "MEMBER", "purpose", "SIGNUP", "result", result);
    }
}
