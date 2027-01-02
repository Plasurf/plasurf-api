package com.plasurf.api.auth.entity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기준: plasurf-docs design/data-model.md member_refresh_tokens (ACTIVE, USED, REVOKED),
 *       design/api/authentication.md "세션 사용 규칙" (이미 소비된 토큰으로 후속 토큰을 다시 발급하지 않는다)
 */
@DisplayName("회원 갱신 토큰")
class MemberRefreshTokenTest {

    private static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final Instant EXPIRES = NOW.plus(Duration.ofDays(7));

    @Test
    @DisplayName("ACTIVE 토큰은 만료 1마이크로초 전까지 쓸 수 있고 정각부터는 쓸 수 없다")
    void usableUntilExpiry() {
        MemberRefreshToken token = MemberRefreshToken.issue(UUID.randomUUID(), new byte[32], NOW, EXPIRES);

        assertThat(token.isUsableAt(EXPIRES.minusNanos(1_000))).isTrue();
        assertThat(token.isUsableAt(EXPIRES)).isFalse();
    }

    @Test
    @DisplayName("소비한 토큰은 만료 전이어도 다시 쓸 수 없다")
    void consumedTokenIsNotUsable() {
        MemberRefreshToken token = MemberRefreshToken.issue(UUID.randomUUID(), new byte[32], NOW, EXPIRES);

        token.consume(NOW);

        assertThat(token.isUsableAt(NOW)).isFalse();
    }

    @Test
    @DisplayName("폐기한 토큰은 만료 전이어도 쓸 수 없다")
    void revokedTokenIsNotUsable() {
        MemberRefreshToken token = MemberRefreshToken.issue(UUID.randomUUID(), new byte[32], NOW, EXPIRES);

        token.revoke(NOW);

        assertThat(token.isUsableAt(NOW)).isFalse();
    }
}
