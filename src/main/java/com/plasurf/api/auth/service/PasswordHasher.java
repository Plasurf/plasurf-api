package com.plasurf.api.auth.service;

import java.text.Normalizer;
import java.util.UUID;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 비밀번호의 저장용 해시. 매개변수를 담은 Argon2id 인코딩 문자열($argon2id$v=19$m=...)을 password_hash에 저장한다.
 * 근거: plasurf-docs design/authentication.md "비밀번호 설정과 재설정" (19 MiB, 2회, 병렬 1, 솔트 16바이트, 출력 32바이트)
 *
 * NFC로 바꾼 값을 해시한다. 이유: 문서가 길이를 NFC 뒤에 세므로 같은 비밀번호로 본 입력은 해시도 같아야 한다.
 *   그러지 않으면 결합 문자로 입력하는 기기에서 로그인이 실패한다. 앞뒤 공백은 지우지 않는다.
 */
@Component
public class PasswordHasher {

    private static final int SALT_BYTES = 16;
    private static final int HASH_BYTES = 32;
    private static final int PARALLELISM = 1;
    /** Argon2PasswordEncoder의 메모리 단위는 KiB다. 19 MiB = 19 * 1024 KiB */
    private static final int MEMORY_KIB = 19 * 1024;
    private static final int ITERATIONS = 2;

    private final Argon2PasswordEncoder encoder =
            new Argon2PasswordEncoder(SALT_BYTES, HASH_BYTES, PARALLELISM, MEMORY_KIB, ITERATIONS);

    /**
     * 저장된 해시가 없을 때 비교하는 해시. 앱 시작 때 임의 값으로 한 번 만든다. 어떤 입력과도 맞지 않는다.
     * 근거: design/authentication.md "로그인 실패 제한"(없는 이메일과 비밀번호 없는 계정도 같은 매개변수의 Argon2id 검증을 한 번 수행)
     */
    private final String dummyHash = encoder.encode(UUID.randomUUID().toString());

    public String hash(String raw) {
        return encoder.encode(Normalizer.normalize(raw, Normalizer.Form.NFC));
    }

    /**
     * @param encoded 저장된 해시. 계정이나 비밀번호가 없으면 null이다. 이때도 더미 해시로 같은 비용의 검증을 하고 false를 돌려준다.
     *   응답 시간으로 계정 존재 여부가 드러나지 않게 하려는 것이다. Argon2PasswordEncoder는 null이면 검증 없이 바로 false라 쓰지 않는다.
     */
    public boolean matches(String raw, String encoded) {
        String normalized = Normalizer.normalize(raw, Normalizer.Form.NFC);
        if (encoded == null) {
            encoder.matches(normalized, dummyHash);
            return false;
        }
        return encoder.matches(normalized, encoded);
    }
}
