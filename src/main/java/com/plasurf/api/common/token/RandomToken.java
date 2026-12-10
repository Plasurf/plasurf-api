package com.plasurf.api.common.token;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 브라우저에 주는 무작위 토큰(가입 세션, 갱신 토큰, OAuth state 등)과 DB에 저장할 해시.
 *
 * 값: SecureRandom 32바이트를 패딩 없는 base64url(43자)로. 저장: 그 문자열의 SHA-256(32바이트). 원문은 저장하지 않는다.
 * 이유: 256비트 무작위 값은 해시를 거꾸로 찾을 수 없어 HMAC 키나 느린 해시가 주는 이득이 없고,
 *       같은 입력이 늘 같은 해시라 고유 인덱스로 찾을 수 있다.
 * 근거: 문서에 방식이 없어 정했다(2026-12-10). plasurf-docs design/authentication.md "회원 가입과 동의"("가입용 무작위 토큰"),
 *       design/data-model.md signup_sessions.session_token_hash
 */
public record RandomToken(String value, byte[] hash) {

    private static final int BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    public static RandomToken generate() {
        byte[] bytes = new byte[BYTES];
        RANDOM.nextBytes(bytes);
        String value = ENCODER.encodeToString(bytes);
        return new RandomToken(value, hashOf(value));
    }

    /** 브라우저가 돌려준 토큰으로 저장된 행을 찾을 때 쓴다. */
    public static byte[] hashOf(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256은 모든 JDK가 제공해야 한다", e);
        }
    }

    /** 기본 toString은 원문을 찍는다. 예외나 로그로 새지 않게 가린다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "RandomToken[value=<hidden>]";
    }
}
