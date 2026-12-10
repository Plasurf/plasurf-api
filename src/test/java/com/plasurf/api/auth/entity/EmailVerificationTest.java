package com.plasurf.api.auth.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.infra.mail.EmailSendResult;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/authentication.md "이메일 확인과 발송", design/data-model.md email_verifications */
@DisplayName("이메일 인증")
class EmailVerificationTest {

    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");

    @Test
    @DisplayName("이메일은 앞뒤 공백을 지우고 소문자로 정규화한다")
    void normalizesEmail() {
        assertThat(EmailVerification.normalizeEmail("  Surfer@Example.COM\t")).isEqualTo("surfer@example.com");
    }

    @Nested
    @DisplayName("발송 한도")
    class RetryAfter {

        @Test
        @DisplayName("구간 안 발송이 한도보다 적으면 기다리지 않는다")
        void belowLimit() {
            assertThat(EmailVerification.retryAfter(times(4), NOW)).isEmpty();
        }

        @Test
        @DisplayName("한도와 같으면 가장 이른 발송이 구간 밖으로 나갈 때까지 기다린다")
        void atLimit() {
            List<Instant> sendTimes = List.of(NOW.minus(Duration.ofMinutes(9)).minusMillis(30_500),
                    NOW.minusSeconds(240), NOW.minusSeconds(180), NOW.minusSeconds(120), NOW.minusSeconds(60));

            assertThat(EmailVerification.retryAfter(sendTimes, NOW)).hasValue(Duration.ofMillis(29_500));
        }

        @Test
        @DisplayName("한도보다 많으면 한도 아래로 내려가는 때까지 기다린다")
        void aboveLimit() {
            List<Instant> sendTimes = List.of(NOW.minusSeconds(500), NOW.minusSeconds(400),
                    NOW.minusSeconds(300), NOW.minusSeconds(200), NOW.minusSeconds(100), NOW.minusSeconds(50));

            assertThat(EmailVerification.retryAfter(sendTimes, NOW)).hasValue(Duration.ofSeconds(200));
        }

        private List<Instant> times(int count) {
            return java.util.stream.IntStream.range(0, count).mapToObj(i -> NOW.minusSeconds(60L * (count - i))).toList();
        }
    }

    @Test
    @DisplayName("접수된 코드를 활성화하면 활성화 시각부터 10분 뒤 만료되고, 만료 시각 정각에는 더 기다리지 않는다")
    void activatesFor10Minutes() {
        EmailVerification verification = pending();
        verification.recordSendResult(EmailSendResult.ACCEPTED, NOW);

        verification.activate(NOW);

        assertThat(verification.getAcceptedAt()).isEqualTo(NOW);
        assertThat(verification.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(10)));
        assertThat(verification.isAwaitingVerificationAt(NOW.plus(Duration.ofMinutes(10)).minusNanos(1_000))).isTrue();
        assertThat(verification.isAwaitingVerificationAt(NOW.plus(Duration.ofMinutes(10)))).isFalse();
    }

    @Test
    @DisplayName("무효화한 코드는 기다리지 않는다")
    void invalidated() {
        EmailVerification verification = pending();
        verification.recordSendResult(EmailSendResult.ACCEPTED, NOW);
        verification.activate(NOW);

        verification.invalidate(NOW);

        assertThat(verification.isAwaitingVerificationAt(NOW)).isFalse();
    }

    @Test
    @DisplayName("실패는 FAILED, 접수 미확인은 UNKNOWN이고 둘 다 활성화할 수 없다")
    void unacceptedCannotActivate() {
        EmailVerification failed = pending();
        EmailVerification unknown = pending();

        failed.recordSendResult(EmailSendResult.FAILED, NOW);
        unknown.recordSendResult(EmailSendResult.UNCONFIRMED, NOW);

        assertThat(failed.getSendStatus()).isEqualTo(SendStatus.FAILED);
        assertThat(unknown.getSendStatus()).isEqualTo(SendStatus.UNKNOWN);
        assertThat(unknown.getAcceptedAt()).isNull();
        assertThatThrownBy(() -> failed.activate(NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(pending().isAwaitingVerificationAt(NOW)).isFalse();
    }

    @Nested
    @DisplayName("코드 확인")
    class Verify {

        /** 기준: design/api/authentication.md "코드와 링크의 사용 범위" (최대 10회 입력할 수 있다) */
        @Test
        @DisplayName("9번 틀려도 기다리지만 10번 틀리면 더 기다리지 않는다")
        void tenFailedAttempts() {
            EmailVerification verification = issued();
            for (int i = 0; i < 9; i++) {
                verification.recordFailedAttempt();
            }
            assertThat(verification.isAwaitingVerificationAt(NOW)).isTrue();

            verification.recordFailedAttempt();

            assertThat(verification.getFailedAttempts()).isEqualTo(10);
            assertThat(verification.isAwaitingVerificationAt(NOW)).isFalse();
        }

        @Test
        @DisplayName("저장한 다이제스트와 같은 값만 일치한다")
        void matches() {
            byte[] digest = new byte[32];
            digest[0] = 1;
            EmailVerification verification = EmailVerification.pendingForSignup(UUID.randomUUID(), "a@example.com", digest, NOW);

            assertThat(verification.matches(digest.clone())).isTrue();
            assertThat(verification.matches(new byte[32])).isFalse();
            assertThat(verification.matches(new byte[31])).isFalse();
        }

        /** 기준: design/authentication.md "회원 가입과 동의" (코드 만료 후에도 가입 세션이 유효하면 그 결과로 가입을 마칠 수 있다) */
        @Test
        @DisplayName("확인한 코드는 더 기다리지 않고, 코드 만료 뒤에도 확인 결과로 쓸 수 있다")
        void verified() {
            EmailVerification verification = issued();

            verification.markVerified(NOW);

            assertThat(verification.getVerifiedAt()).isEqualTo(NOW);
            assertThat(verification.isAwaitingVerificationAt(NOW)).isFalse();
            assertThat(verification.hasUsableVerification()).isTrue();
        }

        @Test
        @DisplayName("확인 결과를 무효화하면 쓸 수 없고, 확인하지 않은 코드도 쓸 수 없다")
        void unusableVerification() {
            EmailVerification verified = issued();
            verified.markVerified(NOW);

            verified.invalidate(NOW);

            assertThat(verified.hasUsableVerification()).isFalse();
            assertThat(issued().hasUsableVerification()).isFalse();
        }

        @Test
        @DisplayName("같은 가입 세션의 가입 코드만 이 세션 것이다")
        void belongsTo() {
            UUID sessionId = UUID.randomUUID();
            EmailVerification verification = EmailVerification.pendingForSignup(sessionId, "a@example.com", new byte[32], NOW);

            assertThat(verification.isForSignupSession(sessionId)).isTrue();
            assertThat(verification.isForSignupSession(UUID.randomUUID())).isFalse();
        }

        private EmailVerification issued() {
            EmailVerification verification = pending();
            verification.recordSendResult(EmailSendResult.ACCEPTED, NOW);
            verification.activate(NOW);
            return verification;
        }
    }

    private static EmailVerification pending() {
        return EmailVerification.pendingForSignup(UUID.randomUUID(), "a@example.com", new byte[32], NOW.plusSeconds(5));
    }
}
