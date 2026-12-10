package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.auth.entity.VerificationCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("인증 코드 HMAC")
class EmailCodeDigesterTest {

    private static final String KEY = "k".repeat(32);

    @Test
    @DisplayName("같은 키와 코드면 같은 32바이트 값이고, 키가 다르면 다르다")
    void digests() {
        VerificationCode code = new VerificationCode("012345");

        byte[] first = new EmailCodeDigester(KEY).digest(code);

        assertThat(first).hasSize(32).isEqualTo(new EmailCodeDigester(KEY).digest(code));
        assertThat(new EmailCodeDigester("j".repeat(32)).digest(code)).isNotEqualTo(first);
    }

    @Test
    @DisplayName("키가 32바이트보다 짧으면 만들 수 없다")
    void rejectsShortKey() {
        assertThatThrownBy(() -> new EmailCodeDigester("k".repeat(31))).isInstanceOf(IllegalArgumentException.class);
    }
}
