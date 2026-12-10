package com.plasurf.api.infra.mail;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/authentication.md "이메일 확인과 발송" 2, 3 */
@DisplayName("메일 발송 제한 시간")
class EmailCodeDeliveryTest {

    private static final Duration TIMEOUT = Duration.ofMillis(200);

    @Test
    @DisplayName("가짜 발송기는 접수로 답하고 받은 코드를 남긴다")
    void inMemoryAccepts() {
        InMemoryEmailCodeSender sender = new InMemoryEmailCodeSender();

        EmailSendResult result = new EmailCodeDelivery(sender, TIMEOUT).deliver("a@example.com", "000123");

        assertThat(result).isEqualTo(EmailSendResult.ACCEPTED);
        assertThat(sender.sent()).containsExactly(new InMemoryEmailCodeSender.SentCode("a@example.com", "000123"));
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

        assertThat(new EmailCodeDelivery(slow, TIMEOUT).deliver("a@example.com", "000123")).isEqualTo(EmailSendResult.UNCONFIRMED);
    }

    @Test
    @DisplayName("발송기가 예외를 던지면 실패다")
    void failsOnException() {
        EmailCodeSender broken = (email, code) -> {
            throw new IllegalStateException("연결 실패");
        };

        assertThat(new EmailCodeDelivery(broken, TIMEOUT).deliver("a@example.com", "000123")).isEqualTo(EmailSendResult.FAILED);
    }
}
