package com.plasurf.api.auth.entity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("링크 토큰")
class LinkTokenTest {

    @Test
    @DisplayName("URL에 안전한 64자이고 다시 읽으면 같은 행 ID와 비밀이다")
    void roundTrips() {
        UUID id = UUID.randomUUID();
        LinkToken token = LinkToken.generate(id);

        LinkToken parsed = LinkToken.parse(token.value()).orElseThrow();

        assertThat(token.value()).hasSize(64).matches("[A-Za-z0-9_-]+");
        assertThat(parsed.verificationId()).isEqualTo(id);
        assertThat(parsed.secret()).isEqualTo(token.secret()).hasSize(32);
    }

    @Test
    @DisplayName("같은 행 ID라도 비밀은 매번 다르다")
    void randomSecret() {
        UUID id = UUID.randomUUID();

        assertThat(LinkToken.generate(id).value()).isNotEqualTo(LinkToken.generate(id).value());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "abc", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA+", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="})
    @DisplayName("길이가 64자가 아니거나 base64url이 아닌 문자가 있으면 읽지 않는다")
    void rejectsMalformed(String value) {
        assertThat(LinkToken.parse(value)).isEmpty();
    }

    @Test
    @DisplayName("문자열로 바꿔도 비밀이 드러나지 않는다")
    void hidesSecret() {
        LinkToken token = LinkToken.generate(UUID.randomUUID());

        assertThat(token.toString()).doesNotContain(token.value()).contains("<hidden>");
    }
}
