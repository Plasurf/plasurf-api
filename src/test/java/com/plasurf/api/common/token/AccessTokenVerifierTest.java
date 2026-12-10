package com.plasurf.api.common.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.plasurf.api.common.error.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기준: plasurf-docs design/authentication.md "회원 세션과 갱신" (HS256, iss https://api.plasurf.com, aud plasurf-member, 최대 5분),
 *       design/api/README.md "세션 오류와 재시도" (AUTHENTICATION_REQUIRED, ACCESS_TOKEN_EXPIRED. plasurf-docs PR #4)
 */
@DisplayName("Access JWT 검증")
class AccessTokenVerifierTest {

    /** HS512는 64바이트 이상 키라야 서명된다. 같은 키로 HS512 토큰을 만들려고 64바이트로 둔다. */
    private static final String KEY = "k".repeat(64);
    private static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final Instant EXP = NOW.plus(Duration.ofMinutes(5));

    private final AccessTokenKey key = new AccessTokenKey(KEY);
    private final AccessTokenIssuer issuer = new AccessTokenIssuer(key);
    private final AccessTokenVerifier verifier = new AccessTokenVerifier(key);
    private final UUID account = UUID.randomUUID();
    private final UUID session = UUID.randomUUID();
    private final UUID profile = UUID.randomUUID();

    @Test
    @DisplayName("발급한 토큰에서 계정, 세션, 프로필, 인증 버전을 꺼낸다")
    void readsIssuedToken() {
        String token = issue();

        AccessTokenVerifier.VerifiedAccessToken verified = verifier.verify(token, NOW);

        assertThat(verified).isEqualTo(new AccessTokenVerifier.VerifiedAccessToken(account, session, profile, 3L));
    }

    @Test
    @DisplayName("만료 1초 전에는 받는다")
    void acceptsJustBeforeExpiry() {
        String token = issue();

        assertThat(verifier.verify(token, EXP.minusSeconds(1)).accountId()).isEqualTo(account);
    }

    /** RFC 7519 4.1.4: exp와 같거나 지난 시각에는 받지 않는다. 문서상 발급과 검증이 같은 서버라 여유를 두지 않는다. */
    @Test
    @DisplayName("만료 시각 정각부터 ACCESS_TOKEN_EXPIRED")
    void expiresAtExp() {
        String token = issue();

        assertCode(() -> verifier.verify(token, EXP), "ACCESS_TOKEN_EXPIRED");
    }

    @Test
    @DisplayName("다른 키로 서명했으면 만료됐어도 AUTHENTICATION_REQUIRED")
    void rejectsOtherKeyEvenIfExpired() {
        String token = new AccessTokenIssuer(new AccessTokenKey("o".repeat(32))).issue(account, session, profile, 3, NOW, EXP).value();

        assertCode(() -> verifier.verify(token, NOW), "AUTHENTICATION_REQUIRED");
        assertCode(() -> verifier.verify(token, EXP), "AUTHENTICATION_REQUIRED");
    }

    @Test
    @DisplayName("발급자나 대상이 다르면 만료됐어도 AUTHENTICATION_REQUIRED")
    void rejectsIssuerAndAudience() {
        String otherIssuer = sign(JWSAlgorithm.HS256, claims -> claims.issuer("https://admin.plasurf.com"));
        String otherAudience = sign(JWSAlgorithm.HS256, claims -> claims.audience("plasurf-admin"));

        assertCode(() -> verifier.verify(otherIssuer, NOW), "AUTHENTICATION_REQUIRED");
        assertCode(() -> verifier.verify(otherAudience, NOW), "AUTHENTICATION_REQUIRED");
        assertCode(() -> verifier.verify(otherAudience, EXP), "AUTHENTICATION_REQUIRED");
    }

    /** 같은 키의 HS512도 MAC 검증은 통과한다. 알고리즘을 따로 보지 않으면 받아 버린다. */
    @Test
    @DisplayName("HS256이 아니면 같은 키로 서명했어도 AUTHENTICATION_REQUIRED")
    void rejectsOtherAlgorithm() {
        String hs512 = sign(JWSAlgorithm.HS512, UnaryOperator.identity());
        String unsigned = new PlainJWT(claims().build()).serialize();

        assertCode(() -> verifier.verify(hs512, NOW), "AUTHENTICATION_REQUIRED");
        assertCode(() -> verifier.verify(unsigned, NOW), "AUTHENTICATION_REQUIRED");
    }

    @Test
    @DisplayName("JWT 형식이 아니거나 필수 클레임이 없거나 틀리면 AUTHENTICATION_REQUIRED")
    void rejectsMalformed() {
        String noExp = sign(JWSAlgorithm.HS256, claims -> claims.expirationTime(null));
        String badSubject = sign(JWSAlgorithm.HS256, claims -> claims.subject("not-a-uuid"));
        String noAuthVersion = sign(JWSAlgorithm.HS256, claims -> claims.claim("auth_version", null));

        assertCode(() -> verifier.verify("not.a.jwt", NOW), "AUTHENTICATION_REQUIRED");
        assertCode(() -> verifier.verify("", NOW), "AUTHENTICATION_REQUIRED");
        assertCode(() -> verifier.verify(noExp, NOW), "AUTHENTICATION_REQUIRED");
        assertCode(() -> verifier.verify(badSubject, NOW), "AUTHENTICATION_REQUIRED");
        assertCode(() -> verifier.verify(noAuthVersion, NOW), "AUTHENTICATION_REQUIRED");
    }

    /**
     * 클레임이 깨진 토큰은 갱신해도 쓸 수 없으므로 "갱신하라"(EXPIRED)고 답하지 않는다(PR #32 리뷰).
     * 가설: 만료를 클레임 확인보다 먼저 보면 만료 시각이 지난 깨진 토큰이 ACCESS_TOKEN_EXPIRED가 된다.
     */
    @Test
    @DisplayName("필수 클레임이 빠졌거나 틀리면 만료됐어도 AUTHENTICATION_REQUIRED")
    void rejectsMalformedEvenIfExpired() {
        String noSession = sign(JWSAlgorithm.HS256, claims -> claims.claim("sid", null));
        String textAuthVersion = sign(JWSAlgorithm.HS256, claims -> claims.claim("auth_version", "3"));

        assertCode(() -> verifier.verify(noSession, EXP), "AUTHENTICATION_REQUIRED");
        assertCode(() -> verifier.verify(textAuthVersion, EXP), "AUTHENTICATION_REQUIRED");
    }

    /**
     * 정수가 아닌 인증 버전을 정수로 내려 받으면 1.5가 1과 같아져 계정 인증 버전 확인을 통과할 수 있다(PR #32 2차 리뷰).
     * 가설: getLongClaim은 Number를 longValue()로 내리므로 1.5를 1로 받는다.
     */
    @Test
    @DisplayName("인증 버전이 정수가 아니거나 long 범위를 넘으면 만료 전후 모두 AUTHENTICATION_REQUIRED")
    void rejectsNonIntegerAuthVersion() {
        Object[] values = {1.5, 1.0, true, new java.math.BigInteger("9223372036854775808")};
        for (Object value : values) {
            String token = sign(JWSAlgorithm.HS256, claims -> claims.claim("auth_version", value));

            assertCode(() -> verifier.verify(token, NOW), "AUTHENTICATION_REQUIRED");
            assertCode(() -> verifier.verify(token, EXP), "AUTHENTICATION_REQUIRED");
        }
    }

    private String issue() {
        return issuer.issue(account, session, profile, 3, NOW, NOW.plus(Duration.ofDays(7))).value();
    }

    private JWTClaimsSet.Builder claims() {
        return new JWTClaimsSet.Builder()
                .subject(account.toString())
                .claim("sid", session.toString())
                .claim("profile_id", profile.toString())
                .claim("auth_version", 3L)
                .issuer("https://api.plasurf.com")
                .audience("plasurf-member")
                .issueTime(Date.from(NOW))
                .expirationTime(Date.from(EXP));
    }

    private String sign(JWSAlgorithm algorithm, UnaryOperator<JWTClaimsSet.Builder> change) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader(algorithm), change.apply(claims()).build());
            jwt.sign(new MACSigner(KEY.getBytes(StandardCharsets.UTF_8)));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 실패해도 토큰 원문이 찍히지 않게 코드만 비교한다. */
    private static void assertCode(Runnable call, String code) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).as("오류 코드").isEqualTo(code));
    }
}
