package com.plasurf.api.auth.entity;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/authentication.md "이메일 확인과 발송" 5 (숫자 코드는 6자리) */
@DisplayName("인증 코드")
class VerificationCodeTest {

    @Test
    @DisplayName("작은 수도 앞을 0으로 채워 6자리 문자열이다")
    void keepsLeadingZeros() {
        assertThat(VerificationCode.of(0).value()).isEqualTo("000000");
        assertThat(VerificationCode.of(42).value()).isEqualTo("000042");
        assertThat(VerificationCode.of(999_999).value()).isEqualTo("999999");
    }

    @Test
    @DisplayName("만든 코드는 6자리 숫자이고 toString에 원문이 없다")
    void generates() {
        VerificationCode code = VerificationCode.generate();

        assertThat(code.value()).matches("[0-9]{6}");
        assertThat(code.toString()).doesNotContain(code.value());
    }
}
