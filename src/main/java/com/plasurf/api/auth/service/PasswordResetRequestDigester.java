package com.plasurf.api.auth.service;

import com.plasurf.api.auth.entity.PasswordResetScope;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 재설정 링크 요청 집계의 scope_key. 원문 이메일과 IP는 DB에 두지 않는다. 입력에 용도, 인증 영역, 범위를 넣는다.
 * 근거: plasurf-docs design/data-model.md password_reset_requests (재설정 요청 집계용 키)
 */
@Component
public class PasswordResetRequestDigester {

    private static final String ALGORITHM = "HmacSHA256";
    private static final int MIN_KEY_BYTES = 32;

    private final SecretKeySpec key;

    public PasswordResetRequestDigester(@Value("${plasurf.password-reset-hmac-key}") String key) {
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        // 공백만으로 된 값은 길이를 채워도 비밀이 없는 키라 거부한다(LoginThrottleDigester와 같다).
        if (bytes.length < MIN_KEY_BYTES || key.isBlank()) {
            throw new IllegalArgumentException("plasurf.password-reset-hmac-key는 공백이 아닌 " + MIN_KEY_BYTES + "바이트 이상이어야 한다");
        }
        this.key = new SecretKeySpec(bytes, ALGORITHM);
    }

    public byte[] digest(PasswordResetScope scope, String value) {
        String input = "password-reset:" + PasswordResetScope.MEMBER_REALM + ":" + scope.name() + ":" + value;
        try {
            // Mac은 스레드 안전하지 않아 매번 만든다.
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256은 모든 JDK가 제공해야 한다", e);
        }
    }
}
