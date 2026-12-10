package com.plasurf.api.auth.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 로그인 실패 집계의 scope_key. 정규화 이메일이나 접속 출처 문자열의 HMAC-SHA256이다. 원문 이메일과 IP는 DB에 두지 않는다.
 * 근거: plasurf-docs design/authentication.md "로그인 실패 제한"(다른 용도와 나눈 전용 키, 32바이트 이상), design/data-model.md login_throttles
 *
 * EmailCodeDigester와 같은 방식이고 키만 다르다. 가입 흐름을 건드리지 않으려고 공통 클래스로 묶지 않았다.
 */
@Component
public class LoginThrottleDigester {

    private static final String ALGORITHM = "HmacSHA256";
    /** 근거: 같은 절 "로그인 제한 전용 키(32바이트 이상)" */
    private static final int MIN_KEY_BYTES = 32;

    private final SecretKeySpec key;

    public LoginThrottleDigester(@Value("${plasurf.login-throttle-hmac-key}") String key) {
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        // 공백만으로 된 값은 길이를 채워도 비밀이 없는 키라 거부한다(EmailCodeDigester와 같다).
        if (bytes.length < MIN_KEY_BYTES || key.isBlank()) {
            throw new IllegalArgumentException("plasurf.login-throttle-hmac-key는 공백이 아닌 " + MIN_KEY_BYTES + "바이트 이상이어야 한다");
        }
        this.key = new SecretKeySpec(bytes, ALGORITHM);
    }

    public byte[] digest(String value) {
        try {
            // Mac은 스레드 안전하지 않아 매번 만든다.
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256은 모든 JDK가 제공해야 한다", e);
        }
    }
}
