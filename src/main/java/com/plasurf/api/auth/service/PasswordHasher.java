package com.plasurf.api.auth.service;

import java.text.Normalizer;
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

    public String hash(String raw) {
        return encoder.encode(Normalizer.normalize(raw, Normalizer.Form.NFC));
    }

    public boolean matches(String raw, String encoded) {
        return encoder.matches(Normalizer.normalize(raw, Normalizer.Form.NFC), encoded);
    }
}
