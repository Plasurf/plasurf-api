package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/authentication.md "로그인 실패 제한"(로그인 제한 전용 키, 32바이트 이상) */
@DisplayName("로그인 실패 집계 HMAC")
class LoginThrottleDigesterTest {

    private static final String KEY = "k".repeat(32);

    @Test
    @DisplayName("같은 키와 값이면 같은 32바이트 값이고, 키가 다르면 다르다")
    void digests() {
        byte[] first = new LoginThrottleDigester(KEY).digest("member@example.com");

        assertThat(first).hasSize(32).isEqualTo(new LoginThrottleDigester(KEY).digest("member@example.com"));
        assertThat(new LoginThrottleDigester("j".repeat(32)).digest("member@example.com")).isNotEqualTo(first);
    }

    @Test
    @DisplayName("키가 32바이트보다 짧거나 공백뿐이면 만들 수 없다")
    void rejectsWeakKey() {
        assertThatThrownBy(() -> new LoginThrottleDigester("k".repeat(31))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoginThrottleDigester(" ".repeat(32))).isInstanceOf(IllegalArgumentException.class);
    }
}
