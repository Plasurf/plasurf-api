package com.plasurf.api.auth.dto;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.SignupSession;
import com.plasurf.api.infra.mail.EmailSendResult;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 한 시점에 읽은 코드 행에서 상태 조회의 email, emailVerified, challenge를 함께 계산한다.
 * PR #25 리뷰: 활성 코드와 확인 결과를 따로 읽으면 두 조회 사이에 새 코드 활성화와 확인이 끼어들어
 *   이전 코드의 challenge와 새 확인 결과의 emailVerified: true가 함께 나갔다(고치기 전 같은 입력으로 재현).
 *   동시 조회는 테스트로 재현하기 어려워, 한 쿼리 결과로 계산하는 이 단위 테스트로 대신한다.
 * 기준: plasurf-docs design/api/authentication.md "가입 진행 상태 조회"
 */
@DisplayName("가입 진행 상태 응답")
class SignupStatusResponseTest {

    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private final SignupSession session = SignupSession.start(new byte[32], NOW);

    @Test
    @DisplayName("이전 활성 코드와 새 확인 결과가 함께 보이면 새 확인 결과만 쓴다")
    void latestVerifiedWins() {
        EmailVerification older = issued("old@example.com", NOW);
        EmailVerification newer = issued("new@example.com", NOW.plusSeconds(60));
        newer.markVerified(NOW.plusSeconds(90));

        SignupStatusResponse res = SignupStatusResponse.of(session, List.of(older, newer), NOW.plusSeconds(90), List.of());

        assertThat(res.email()).isEqualTo("new@example.com");
        assertThat(res.emailVerified()).isTrue();
        assertThat(res.challenge()).isNull();
    }

    @Test
    @DisplayName("이전 확인 결과와 새 활성 코드가 함께 보이면 새 코드만 쓴다")
    void latestAwaitingWins() {
        EmailVerification older = issued("old@example.com", NOW);
        older.markVerified(NOW.plusSeconds(30));
        EmailVerification newer = issued("new@example.com", NOW.plusSeconds(60));

        SignupStatusResponse res = SignupStatusResponse.of(session, List.of(newer, older), NOW.plusSeconds(90), List.of());

        assertThat(res.email()).isEqualTo("new@example.com");
        assertThat(res.emailVerified()).isFalse();
        assertThat(res.challenge().expiresAt()).isEqualTo(newer.getExpiresAt());
    }

    @Test
    @DisplayName("가장 늦은 코드가 만료됐으면 email, challenge는 null이고 emailVerified는 false다")
    void latestExpired() {
        EmailVerification only = issued("a@example.com", NOW);

        SignupStatusResponse res = SignupStatusResponse.of(session, List.of(only), NOW.plus(Duration.ofMinutes(10)), List.of());

        assertThat(res.email()).isNull();
        assertThat(res.emailVerified()).isFalse();
        assertThat(res.challenge()).isNull();
    }

    @Test
    @DisplayName("코드 행이 없으면 처음 상태다")
    void none() {
        SignupStatusResponse res = SignupStatusResponse.of(session, List.of(), NOW, List.of());

        assertThat(res.email()).isNull();
        assertThat(res.emailVerified()).isFalse();
        assertThat(res.challenge()).isNull();
    }

    private static EmailVerification issued(String email, Instant at) {
        EmailVerification verification = EmailVerification.pendingForSignup(UUID.randomUUID(), email, new byte[32], at);
        verification.recordSendResult(EmailSendResult.ACCEPTED, at);
        verification.activate(at);
        return verification;
    }
}
