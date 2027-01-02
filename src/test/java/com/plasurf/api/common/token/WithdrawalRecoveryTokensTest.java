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
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기준: plasurf-docs design/authentication.md "탈퇴 복구 인증" 2 (sub, auth_version, 발급과 만료, 발급자, aud withdrawal-recovery,
 *       Access JWT와 같은 서명 방식과 키, 만료는 10분과 purge_after 중 이른 시각. 92358c8)
 * 실패해도 토큰 원문이 찍히지 않게 결과의 유무만 비교한다.
 */
@DisplayName("탈퇴 복구 토큰")
class WithdrawalRecoveryTokensTest {

    /** 같은 키로 HS512 토큰도 만들려고 64바이트로 둔다(AccessTokenVerifierTest와 같다). */
    private static final String KEY = "k".repeat(64);
    private static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final Instant EXP = NOW.plus(Duration.ofMinutes(10));
    private static final Instant FAR = NOW.plus(Duration.ofDays(30));

    private final AccessTokenKey key = new AccessTokenKey(KEY);
    private final WithdrawalRecoveryTokens tokens = new WithdrawalRecoveryTokens(key);
    private final UUID account = UUID.randomUUID();

    @Test
    @DisplayName("문서의 클레임만 담아 HS256으로 서명하고, 검증하면 계정과 인증 버전을 꺼낸다")
    void issuesDocumentedClaims() throws Exception {
        WithdrawalRecoveryTokens.Issued issued = tokens.issue(account, 3, NOW, FAR);

        SignedJWT jwt = SignedJWT.parse(issued.value());
        JWTClaimsSet claims = jwt.getJWTClaimsSet();
        assertThat(jwt.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.HS256);
        assertThat(claims.getClaims()).containsOnlyKeys("sub", "auth_version", "iat", "exp", "iss", "aud");
        assertThat(claims.getIssuer()).isEqualTo("https://api.plasurf.com");
        assertThat(claims.getAudience()).containsExactly("withdrawal-recovery");
        assertThat(claims.getIssueTime().toInstant()).isEqualTo(NOW);
        assertThat(claims.getExpirationTime().toInstant()).isEqualTo(EXP).isEqualTo(issued.expiresAt());
        assertThat(tokens.verify(issued.value(), NOW)).contains(new WithdrawalRecoveryTokens.Verified(account, 3, EXP));
        assertThat(issued.toString().contains(issued.value())).as("toString에 토큰 원문").isFalse();
    }

    @Test
    @DisplayName("만료는 10분과 복구 마감 중 이른 쪽이고, 만료 정각부터 거절한다")
    void expiresAtEarlier() {
        Instant deadline = NOW.plusSeconds(90);
        WithdrawalRecoveryTokens.Issued beforeDeadline = tokens.issue(account, 1, NOW, deadline);
        WithdrawalRecoveryTokens.Issued tenMinutes = tokens.issue(account, 1, NOW, EXP.plusSeconds(1));

        assertThat(beforeDeadline.expiresAt()).isEqualTo(deadline);
        assertThat(tenMinutes.expiresAt()).isEqualTo(EXP);
        assertThat(accepted(tenMinutes.value(), EXP.minusMillis(1))).isTrue();
        assertThat(accepted(tenMinutes.value(), EXP)).isFalse();
    }

    @Test
    @DisplayName("같은 키로 서명했어도 복구 토큰은 Access JWT로, Access JWT는 복구 토큰으로 쓸 수 없다")
    void isNotInterchangeable() {
        String recovery = tokens.issue(account, 1, NOW, FAR).value();
        String access = new AccessTokenIssuer(key).issue(account, UUID.randomUUID(), UUID.randomUUID(), 1, NOW, FAR).value();
        // 대상만 다르고 Access JWT의 나머지 클레임을 모두 갖춘 토큰. 복구 토큰에 sid가 없어서 거절되는 것과 구분한다.
        String fullClaims = sign(JWSAlgorithm.HS256, claims -> claims.claim("sid", account.toString()).claim("profile_id", account.toString()));

        assertThat(accepted(access, NOW)).as("Access JWT를 복구 토큰으로").isFalse();
        for (String token : List.of(recovery, fullClaims)) {
            assertThatThrownBy(() -> new AccessTokenVerifier(key).verify(token, NOW))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("AUTHENTICATION_REQUIRED"));
        }
    }

    @Test
    @DisplayName("없는 쿠키, 다른 키, 다른 알고리즘, 다른 발급자, 빠지거나 틀린 클레임은 거절한다")
    void rejectsOthers() {
        assertThat(accepted(sign(JWSAlgorithm.HS256, UnaryOperator.identity()), NOW)).as("바꾸지 않은 토큰").isTrue();

        assertThat(accepted(null, NOW)).as("쿠키 없음").isFalse();
        assertThat(accepted("", NOW)).as("빈 값").isFalse();
        assertThat(accepted("not.a.jwt", NOW)).as("JWT 아님").isFalse();
        assertThat(accepted(new PlainJWT(claims().build()).serialize(), NOW)).as("서명 없음").isFalse();
        assertThat(accepted(sign(JWSAlgorithm.HS256, claims -> claims.subject(null)), NOW)).as("계정 ID 없음").isFalse();
        assertThat(accepted(new WithdrawalRecoveryTokens(new AccessTokenKey("o".repeat(32))).issue(account, 1, NOW, FAR).value(), NOW)).as("다른 키").isFalse();
        assertThat(accepted(sign(JWSAlgorithm.HS512, UnaryOperator.identity()), NOW)).as("HS512").isFalse();
        assertThat(accepted(sign(JWSAlgorithm.HS256, claims -> claims.issuer("https://admin.plasurf.com")), NOW)).as("발급자").isFalse();
        assertThat(accepted(sign(JWSAlgorithm.HS256, claims -> claims.expirationTime(null)), NOW)).as("만료 없음").isFalse();
        assertThat(accepted(sign(JWSAlgorithm.HS256, claims -> claims.subject("not-a-uuid")), NOW)).as("계정 ID").isFalse();
        assertThat(accepted(sign(JWSAlgorithm.HS256, claims -> claims.claim("auth_version", 1.5)), NOW)).as("인증 버전").isFalse();
    }

    private boolean accepted(String token, Instant now) {
        return tokens.verify(token, now).isPresent();
    }

    private JWTClaimsSet.Builder claims() {
        return new JWTClaimsSet.Builder().subject(account.toString()).claim("auth_version", 1L).issuer("https://api.plasurf.com")
                .audience("withdrawal-recovery").issueTime(Date.from(NOW)).expirationTime(Date.from(EXP));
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
}
