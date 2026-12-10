package com.plasurf.api.common.token;

import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 회원 Access JWT 서명 키. 발급(AccessTokenIssuer)과 검증(AccessTokenVerifier)이 이 빈 하나에서 키를 받는다.
 * 이유: 둘이 설정값을 따로 읽으면 한쪽만 바뀌거나 검사가 달라져도 시작할 때 드러나지 않는다.
 * 근거: plasurf-docs design/authentication.md "회원 세션과 갱신" 1 (HS256, 32바이트 이상 무작위 비밀값)
 */
@Component
public class AccessTokenKey {

    /** 근거: design/authentication.md "회원 세션과 갱신" 1 (32바이트 이상 무작위 비밀값) */
    private static final int MIN_KEY_BYTES = 32;

    private final byte[] bytes;

    public AccessTokenKey(@Value("${plasurf.access-token-signing-key}") String key) {
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        // 공백만으로 된 값은 길이를 채워도 비밀이 없는 키라 거부한다(PR #30 리뷰).
        if (bytes.length < MIN_KEY_BYTES || key.isBlank()) {
            throw new IllegalArgumentException("plasurf.access-token-signing-key는 공백이 아닌 " + MIN_KEY_BYTES + "바이트 이상이어야 한다");
        }
        this.bytes = bytes;
    }

    /** 받는 쪽이 배열을 바꿔도 키가 바뀌지 않게 사본을 준다. */
    byte[] bytes() {
        return bytes.clone();
    }
}
