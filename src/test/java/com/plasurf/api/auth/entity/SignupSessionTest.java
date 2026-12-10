package com.plasurf.api.auth.entity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/authentication.md "회원 가입과 동의" (가입 세션의 초기 유효기간은 발급부터 30분) */
@DisplayName("가입 세션")
class SignupSessionTest {

    private static final byte[] HASH = new byte[32];

    @Test
    @DisplayName("시작 시각부터 정확히 30분 뒤에 만료된다")
    void expiresThirtyMinutesAfterStart() {
        Instant now = Instant.parse("2026-12-10T03:00:00Z");

        SignupSession session = SignupSession.start(HASH, now);

        assertThat(session.getCreatedAt()).isEqualTo(now);
        assertThat(session.getExpiresAt()).isEqualTo(Instant.parse("2026-12-10T03:30:00Z"));
    }

    @Test
    @DisplayName("시각은 DB가 저장하는 마이크로초까지만 쓴다")
    void truncatesToMicros() {
        Instant now = Instant.parse("2026-12-10T03:00:00.123456789Z");

        SignupSession session = SignupSession.start(HASH, now);

        assertThat(session.getCreatedAt()).isEqualTo(Instant.parse("2026-12-10T03:00:00.123456Z"));
        assertThat(session.getExpiresAt()).isEqualTo(Instant.parse("2026-12-10T03:30:00.123456Z"));
    }
}
