package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;
import java.util.function.Supplier;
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

    /**
     * 근거: design/authentication.md "로그인 실패 제한"(등록되지 않은 이메일과 비밀번호가 없는 계정도 같은 매개변수의 Argon2id 검증을 한 번 수행)
     * 시간을 직접 비교하는 이유: 결과는 둘 다 false라 응답만으로는 구별되지 않는다. 다른 점은 걸리는 시간뿐이다.
     * 기계마다 속도가 달라 절댓값 대신 실제 해시 검증과의 비율을 본다. 각각 여러 번 재고 가장 짧은 값을 써 다른 작업의 영향을 줄인다.
     */
    @Test
    @DisplayName("저장된 해시가 없으면 false이고, 실제 해시를 검증하는 것과 비슷한 시간이 걸린다")
    void spendsSameCostWithoutStoredHash() {
        String encoded = hasher.hash("correct horse battery");

        long withHash = fastestNanos(() -> hasher.matches("wrong password", encoded));
        long withoutHash = fastestNanos(() -> hasher.matches("wrong password", null));

        assertThat(hasher.matches("wrong password", null)).isFalse();
        assertThat(withoutHash).as("해시 없을 때 / 있을 때 시간(ns): %d / %d", withoutHash, withHash).isGreaterThan(withHash / 3);
    }

    private static long fastestNanos(Supplier<Boolean> check) {
        long fastest = Long.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            long start = System.nanoTime();
            check.get();
            fastest = Math.min(fastest, System.nanoTime() - start);
        }
        return fastest;
    }
}
