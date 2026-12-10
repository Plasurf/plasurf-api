package com.plasurf.api.common.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기준: plasurf-docs design/authentication.md "회원 세션과 갱신" (HS256, 32바이트 이상 키, 발급 후 최대 5분, 세션 만료를 넘지 않음,
 *       sub, sid, profile_id, auth_version, iss https://api.plasurf.com, aud plasurf-member)
 */
@DisplayName("Access JWT 발급")
class AccessTokenIssuerTest {

    private static final String KEY = "k".repeat(32);
    private static final Instant NOW = Instant.parse("2026-12-10T03:00:00.123456Z");

    private final AccessTokenIssuer issuer = new AccessTokenIssuer(KEY);
    private final UUID account = UUID.randomUUID();
    private final UUID session = UUID.randomUUID();
    private final UUID profile = UUID.randomUUID();

    @Test
    @DisplayName("HS256으로 서명하고 문서의 클레임을 담는다. 시각은 초 단위로 내린다")
    void signsWithDocumentedClaims() throws Exception {
        AccessTokenIssuer.AccessToken token = issuer.issue(account, session, profile, 1, NOW, NOW.plus(Duration.ofDays(7)));

        SignedJWT jwt = SignedJWT.parse(token.value());
        assertThat(jwt.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.HS256);
        assertThat(jwt.verify(new MACVerifier(KEY.getBytes(StandardCharsets.UTF_8)))).isTrue();
        JWTClaimsSet claims = jwt.getJWTClaimsSet();
        assertThat(claims.getSubject()).isEqualTo(account.toString());
        assertThat(claims.getStringClaim("sid")).isEqualTo(session.toString());
        assertThat(claims.getStringClaim("profile_id")).isEqualTo(profile.toString());
        assertThat(claims.getLongClaim("auth_version")).isEqualTo(1L);
        assertThat(claims.getIssuer()).isEqualTo("https://api.plasurf.com");
        assertThat(claims.getAudience()).isEqualTo(List.of("plasurf-member"));
        assertThat(claims.getIssueTime()).isEqualTo(Date.from(Instant.parse("2026-12-10T03:00:00Z")));
        assertThat(claims.getExpirationTime()).isEqualTo(Date.from(Instant.parse("2026-12-10T03:05:00Z")));
        assertThat(token.expiresAt()).isEqualTo(Instant.parse("2026-12-10T03:05:00Z"));
    }

    @Test
    @DisplayName("세션이 5분 안에 끝나면 만료는 세션 만료를 넘지 않는다")
    void neverOutlivesSession() throws Exception {
        Instant sessionEnd = NOW.plus(Duration.ofMinutes(2));

        AccessTokenIssuer.AccessToken token = issuer.issue(account, session, profile, 1, NOW, sessionEnd);

        assertThat(token.expiresAt()).isEqualTo(Instant.parse("2026-12-10T03:02:00Z")).isBeforeOrEqualTo(sessionEnd);
        assertThat(SignedJWT.parse(token.value()).getJWTClaimsSet().getExpirationTime()).isEqualTo(Date.from(token.expiresAt()));
    }

    @Test
    @DisplayName("키가 32바이트보다 짧으면 만들 수 없다")
    void rejectsShortKey() {
        assertThatThrownBy(() -> new AccessTokenIssuer("k".repeat(31))).isInstanceOf(IllegalArgumentException.class);
    }

    /** 길이만 보면 공백 32바이트도 통과해 비밀이 없는 키로 시작한다(PR #30 리뷰). */
    @Test
    @DisplayName("공백만으로 된 키는 32바이트 이상이어도 만들 수 없다")
    void rejectsBlankKey() {
        assertThatThrownBy(() -> new AccessTokenIssuer(" ".repeat(32))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AccessTokenIssuer("\t".repeat(40))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("toString에 토큰 원문이 없다")
    void hidesTokenInToString() {
        AccessTokenIssuer.AccessToken token = issuer.issue(account, session, profile, 1, NOW, NOW.plus(Duration.ofDays(7)));

        assertThat(token.toString()).doesNotContain(token.value());
    }
}
