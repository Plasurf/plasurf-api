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

    /** 길이만 보면 공백 32바이트도 통과해 비밀이 없는 키로 시작한다(PR #30 리뷰). */
    @Test
    @DisplayName("공백만으로 된 키는 32바이트 이상이어도 만들 수 없다")
    void rejectsBlankKey() {
        assertThatThrownBy(() -> new EmailCodeDigester(" ".repeat(32))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EmailCodeDigester("\t".repeat(40))).isInstanceOf(IllegalArgumentException.class);
    }
}
