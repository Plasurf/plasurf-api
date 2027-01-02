package com.plasurf.api.auth.entity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기준: plasurf-docs design/authentication.md "회원 세션과 갱신" (로그인 또는 마지막 성공한 갱신부터 7일, 로그인부터 최대 30일),
 *       design/api/authentication.md "세션 사용 규칙" (두 만료 시각 중 먼저 오는 시점부터 토큰을 발급할 수 없다)
 */
@DisplayName("회원 세션")
class MemberSessionTest {

    private static final Instant LOGIN = Instant.parse("2026-12-10T03:00:00Z");
    private static final UUID ACCOUNT = UUID.randomUUID();

    @Test
    @DisplayName("유휴 만료 1마이크로초 전까지 쓸 수 있고 정각부터는 쓸 수 없다")
    void usableUntilIdleExpiry() {
        MemberSession session = MemberSession.open(ACCOUNT, LOGIN);
        Instant idle = LOGIN.plus(Duration.ofDays(7));

        assertThat(session.isUsableAt(idle.minusNanos(1_000))).isTrue();
        assertThat(session.isUsableAt(idle)).isFalse();
    }

    @Test
    @DisplayName("갱신하면 유휴 만료가 그 시각부터 7일로 늘고 last_seen_at이 바뀐다")
    void extendMovesIdleExpiry() {
        MemberSession session = MemberSession.open(ACCOUNT, LOGIN);
        Instant now = LOGIN.plus(Duration.ofDays(6));

        session.extend(now);

        assertThat(session.getLastSeenAt()).isEqualTo(now);
        assertThat(session.getIdleExpiresAt()).isEqualTo(now.plus(Duration.ofDays(7)));
        assertThat(session.expiresAt()).isEqualTo(now.plus(Duration.ofDays(7)));
        assertThat(session.isUsableAt(LOGIN.plus(Duration.ofDays(7)))).as("처음 유휴 만료를 지나도 쓸 수 있다").isTrue();
    }

    @Test
    @DisplayName("갱신해도 유휴 만료는 최대 만료(로그인부터 30일)를 넘지 않고, 최대 만료 정각부터는 쓸 수 없다")
    void extendStopsAtAbsoluteExpiry() {
        MemberSession session = MemberSession.open(ACCOUNT, LOGIN);
        Instant absolute = LOGIN.plus(Duration.ofDays(30));
        session.extend(LOGIN.plus(Duration.ofDays(6)));
        session.extend(LOGIN.plus(Duration.ofDays(12)));
        session.extend(LOGIN.plus(Duration.ofDays(18)));

        session.extend(LOGIN.plus(Duration.ofDays(25)));

        assertThat(session.getIdleExpiresAt()).isEqualTo(absolute);
        assertThat(session.expiresAt()).isEqualTo(absolute);
        assertThat(session.isUsableAt(absolute.minusNanos(1_000))).isTrue();
        assertThat(session.isUsableAt(absolute)).isFalse();
    }

    @Test
    @DisplayName("갱신 시각은 DB가 저장하는 마이크로초까지만 쓴다")
    void extendTruncatesToMicros() {
        MemberSession session = MemberSession.open(ACCOUNT, LOGIN);
        Instant now = Instant.parse("2026-12-11T03:00:00.123456789Z");

        session.extend(now);

        assertThat(session.getLastSeenAt()).isEqualTo(Instant.parse("2026-12-11T03:00:00.123456Z"));
        assertThat(session.getIdleExpiresAt()).isEqualTo(Instant.parse("2026-12-18T03:00:00.123456Z"));
    }

    /** 근거: plasurf-docs design/api/authentication.md "로그아웃", design/data-model.md member_sessions.revoke_reason */
    @Test
    @DisplayName("로그아웃으로 폐기하면 만료 전이어도 쓸 수 없고, 폐기 시각은 마이크로초까지, 사유는 LOGOUT이다")
    void revokeByLogoutEndsSession() {
        MemberSession session = MemberSession.open(ACCOUNT, LOGIN);
        Instant at = LOGIN.plusNanos(1_234_567);

        session.revokeByLogout(at);

        assertThat(session.isUsableAt(at)).isFalse();
        assertThat(session.getRevokedAt()).isEqualTo(LOGIN.plusNanos(1_234_000));
        assertThat(session.getRevokeReason()).isEqualTo("LOGOUT");
    }
}
