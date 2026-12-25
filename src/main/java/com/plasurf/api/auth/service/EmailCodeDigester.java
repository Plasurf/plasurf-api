package com.plasurf.api.auth.service;

import com.plasurf.api.auth.entity.LinkToken;
import com.plasurf.api.auth.entity.VerificationCode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 이메일 인증 코드의 저장용 검증값(secret_digest). HMAC-SHA256이고 키는 환경 변수로 받는다.
 *
 * 직접 정함(2026-12-10, C3 작업 지시): 6자리 코드는 경우의 수가 100만이라 단순 해시는 DB가 새면 바로 뒤집힌다.
 *   키가 DB 밖에 있으면 DB만으로는 뒤집을 수 없다. 로그인 실패 집계(login_throttles)가 HMAC을 쓰는 것과 맞춘다.
 * 근거: plasurf-docs design/data-model.md email_verifications.secret_digest ("일회용 코드·링크 토큰 검증값")
 * 링크 토큰(LinkToken)도 같은 키로 만든다. 작업 지시(E 비밀번호 재설정 "정해진 것")가 같은 키 관리를 따르게 했다. 새 Secret이 없다.
 *   RandomToken처럼 SHA-256만 써도 256비트 비밀은 뒤집을 수 없지만, 같은 컬럼의 값을 한 방식으로 만든다.
 */
@Component
public class EmailCodeDigester {

    private static final String ALGORITHM = "HmacSHA256";
    /** 직접 정함: HMAC-SHA256 출력 길이(32바이트)보다 짧은 키는 받지 않는다. */
    private static final int MIN_KEY_BYTES = 32;

    private final SecretKeySpec key;

    public EmailCodeDigester(@Value("${plasurf.email-code-hmac-key}") String key) {
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        // 공백만으로 된 값은 길이를 채워도 비밀이 없는 키라 거부한다(PR #30 리뷰).
        if (bytes.length < MIN_KEY_BYTES || key.isBlank()) {
            throw new IllegalArgumentException("plasurf.email-code-hmac-key는 공백이 아닌 " + MIN_KEY_BYTES + "바이트 이상이어야 한다");
        }
        this.key = new SecretKeySpec(bytes, ALGORITHM);
    }

    public byte[] digest(VerificationCode code) {
        return hmac(code.value().getBytes(StandardCharsets.UTF_8));
    }

    /** 비밀 부분만 넣는다. 행 ID는 행을 찾는 데 쓰고 검증값에는 넣지 않는다. */
    public byte[] digest(LinkToken token) {
        return digestLinkSecret(token.secret());
    }

    /** 발급할 때는 행 ID가 생기기 전이라 비밀만 받는다. */
    public byte[] digestLinkSecret(byte[] secret) {
        return hmac(secret);
    }

    private byte[] hmac(byte[] input) {
        try {
            // Mac은 스레드 안전하지 않아 매번 만든다.
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return mac.doFinal(input);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256은 모든 JDK가 제공해야 한다", e);
        }
    }
}
