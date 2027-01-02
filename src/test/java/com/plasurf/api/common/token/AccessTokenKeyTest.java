package com.plasurf.api.common.token;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/authentication.md "회원 세션과 갱신" 1 (32바이트 이상 무작위 비밀값) */
@DisplayName("Access JWT 서명 키")
class AccessTokenKeyTest {

    @Test
    @DisplayName("키가 32바이트보다 짧으면 만들 수 없다")
    void rejectsShortKey() {
        assertThatThrownBy(() -> new AccessTokenKey("k".repeat(31))).isInstanceOf(IllegalArgumentException.class);
    }

    /** 길이만 보면 공백 32바이트도 통과해 비밀이 없는 키로 시작한다(PR #30 리뷰). */
    @Test
    @DisplayName("공백만으로 된 키는 32바이트 이상이어도 만들 수 없다")
    void rejectsBlankKey() {
        assertThatThrownBy(() -> new AccessTokenKey(" ".repeat(32))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AccessTokenKey("\t".repeat(40))).isInstanceOf(IllegalArgumentException.class);
    }
}
