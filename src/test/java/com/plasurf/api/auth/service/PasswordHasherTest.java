package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/authentication.md "비밀번호 설정과 재설정" (Argon2id, 19 MiB, 2회, 병렬 1, 솔트 16바이트, 출력 32바이트, 인코딩 문자열) */
@DisplayName("비밀번호 해시")
class PasswordHasherTest {

    private final PasswordHasher hasher = new PasswordHasher();

    @Test
    @DisplayName("문서의 매개변수를 담은 Argon2id 인코딩 문자열로 만든다")
    void encodesWithDocumentedParameters() {
        String encoded = hasher.hash("correct horse battery");

        // $argon2id$v=19$m=19456,t=2,p=1$<솔트>$<해시>. 19 MiB = 19456 KiB
        String[] parts = encoded.split("\\$");
        assertThat(parts[1]).isEqualTo("argon2id");
        assertThat(parts[2]).isEqualTo("v=19");
        assertThat(parts[3]).isEqualTo("m=19456,t=2,p=1");
        assertThat(Base64.getDecoder().decode(parts[4])).hasSize(16);
        assertThat(Base64.getDecoder().decode(parts[5])).hasSize(32);
    }

    @Test
    @DisplayName("같은 비밀번호도 솔트가 달라 해시가 다르다")
    void usesRandomSalt() {
        assertThat(hasher.hash("correct horse battery")).isNotEqualTo(hasher.hash("correct horse battery"));
    }

    @Test
    @DisplayName("NFC로 바꾼 값을 해시한다: 결합 문자로 쓴 같은 글자도 맞는다")
    void hashesNfcForm() {
        String encoded = hasher.hash("café au lait!");

        assertThat(hasher.matches("café au lait!", encoded)).isTrue();
        assertThat(hasher.matches("cafe au lait!", encoded)).isFalse();
    }
}
