package com.plasurf.api.common.token;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 회원 Access JWT를 HS256으로 서명해 발급한다. JWT는 저장하지 않는다. 검증은 회원 인증 처리를 만들 때 붙인다.
 * 근거: plasurf-docs design/authentication.md "회원 세션과 갱신" (클레임, 최대 5분, 세션 만료를 넘지 않음, HS256, 32바이트 이상 키)
 */
@Component
public class AccessTokenIssuer {

    /** 근거: design/authentication.md "회원 세션과 갱신" 1 (유효시간은 발급 후 최대 5분) */
    public static final Duration LIFETIME = Duration.ofMinutes(5);
    static final String ISSUER = "https://api.plasurf.com";
    static final String AUDIENCE = "plasurf-member";
    /** 근거: design/authentication.md "회원 세션과 갱신" 1 (32바이트 이상 무작위 비밀값) */
    private static final int MIN_KEY_BYTES = 32;

    private final MACSigner signer;

    public AccessTokenIssuer(@Value("${plasurf.access-token-signing-key}") String key) {
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        // 공백만으로 된 값은 길이를 채워도 비밀이 없는 키라 거부한다(PR #30 리뷰).
        if (bytes.length < MIN_KEY_BYTES || key.isBlank()) {
            throw new IllegalArgumentException("plasurf.access-token-signing-key는 공백이 아닌 " + MIN_KEY_BYTES + "바이트 이상이어야 한다");
        }
        try {
            this.signer = new MACSigner(bytes);
        } catch (JOSEException e) {
            throw new IllegalArgumentException("Access JWT 서명 키를 쓸 수 없다", e);
        }
    }

    /**
     * 발급과 만료 시각은 초 단위로 내린다. JWT의 시각이 초 단위라 응답의 expiresAt과 토큰의 exp를 같게 하려는 것이다.
     * 내리기만 하므로 만료가 세션 만료를 넘지 않는다.
     *
     * @param sessionExpiresAt 회원 세션의 두 만료(유휴, 최대) 중 이른 시각
     */
    public AccessToken issue(UUID accountId, UUID sessionId, UUID profileId, long authVersion, Instant now, Instant sessionExpiresAt) {
        Instant issuedAt = now.truncatedTo(ChronoUnit.SECONDS);
        Instant latest = issuedAt.plus(LIFETIME);
        Instant expiresAt = (sessionExpiresAt.isBefore(latest) ? sessionExpiresAt : latest).truncatedTo(ChronoUnit.SECONDS);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(accountId.toString())
                .claim("sid", sessionId.toString())
                .claim("profile_id", profileId.toString())
                .claim("auth_version", authVersion)
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .issueTime(Date.from(issuedAt))
                .expirationTime(Date.from(expiresAt))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        try {
            jwt.sign(signer);
        } catch (JOSEException e) {
            throw new IllegalStateException("Access JWT에 서명하지 못했다", e);
        }
        return new AccessToken(jwt.serialize(), expiresAt);
    }

    public record AccessToken(String value, Instant expiresAt) {

        /** 기본 toString은 토큰 원문을 찍는다 (docs/code-guide.md "9. 로그"). */
        @Override
        public String toString() {
            return "AccessToken[value=<hidden>, expiresAt=" + expiresAt + "]";
        }
    }
}
