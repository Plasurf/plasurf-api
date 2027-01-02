package com.plasurf.api.common.token;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("무작위 토큰")
class RandomTokenTest {

    @Test
    @DisplayName("32바이트 무작위 값을 패딩 없는 base64url 43자로 만든다")
    void encodes32BytesAsBase64Url() {
        RandomToken token = RandomToken.generate();

        assertThat(token.value()).hasSize(43).matches("[A-Za-z0-9_-]+");
        assertThat(Base64.getUrlDecoder().decode(token.value())).hasSize(32);
    }

    @Test
    @DisplayName("해시는 토큰 문자열의 SHA-256이고 같은 값이면 늘 같다")
    void hashIsSha256OfValue() throws Exception {
        RandomToken token = RandomToken.generate();
        byte[] expected = MessageDigest.getInstance("SHA-256").digest(token.value().getBytes(StandardCharsets.UTF_8));

        assertThat(token.hash()).isEqualTo(expected);
        assertThat(RandomToken.hashOf(token.value())).isEqualTo(expected).hasSize(32);
    }

    @Test
    @DisplayName("만들 때마다 다른 값이다")
    void generatesDifferentValues() {
        assertThat(RandomToken.generate().value()).isNotEqualTo(RandomToken.generate().value());
    }

    @Test
    @DisplayName("문자열로 바꿔도 토큰 원문이 드러나지 않는다")
    void toStringHidesValue() {
        RandomToken token = RandomToken.generate();

        assertThat(token.toString()).doesNotContain(token.value());
    }
}
