package com.plasurf.api.common.token;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * 탈퇴 복구 토큰의 발급과 검증. 저장하지 않는다. 계정 상태, 인증 버전, 복구 마감은 여기서 보지 않는다(WithdrawalRecoveryService).
 * 로그인 서비스 밖에 둔 이유: 소셜 로그인의 withdrawalPending도 같은 토큰을 발급한다.
 * Access JWT와 대상(aud)만 달라 대상 확인이 두 토큰을 서로 대신 쓰지 못하게 막는다. 확인 규칙은 AccessTokenVerifier와 같다.
 * 근거: plasurf-docs design/authentication.md "탈퇴 복구 인증" (클레임, 만료, Access JWT와 같은 서명 방식, 키, 발급자. 92358c8)
 */
@Component
public class WithdrawalRecoveryTokens {

    /** 근거: design/authentication.md "탈퇴 복구 인증" 2 (발급 후 10분과 purge_after 중 이른 시각) */
    public static final Duration LIFETIME = Duration.ofMinutes(10);
    static final String AUDIENCE = "withdrawal-recovery";

    private final MACSigner signer;
    private final MACVerifier macVerifier;

    public WithdrawalRecoveryTokens(AccessTokenKey key) {
        try {
            this.signer = new MACSigner(key.bytes());
            this.macVerifier = new MACVerifier(key.bytes());
        } catch (JOSEException e) {
            throw new IllegalArgumentException("탈퇴 복구 토큰 서명 키를 쓸 수 없다", e);
        }
    }

    /** 시각은 초 단위로 내린다(AccessTokenIssuer.issue와 같다). 내리기만 하므로 만료가 복구 마감을 넘지 않는다. */
    public Issued issue(UUID accountId, long authVersion, Instant now, Instant recoveryDeadline) {
        Instant issuedAt = now.truncatedTo(ChronoUnit.SECONDS);
        Instant latest = issuedAt.plus(LIFETIME);
        Instant expiresAt = (recoveryDeadline.isBefore(latest) ? recoveryDeadline : latest).truncatedTo(ChronoUnit.SECONDS);
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                .subject(accountId.toString())
                .claim(AccessTokenIssuer.AUTH_VERSION, authVersion)
                .issuer(AccessTokenIssuer.ISSUER)
                .audience(AUDIENCE)
                .issueTime(Date.from(issuedAt))
                .expirationTime(Date.from(expiresAt))
                .build());
        try {
            jwt.sign(signer);
        } catch (JOSEException e) {
            throw new IllegalStateException("탈퇴 복구 토큰에 서명하지 못했다", e);
        }
        return new Issued(jwt.serialize(), expiresAt);
    }

    /**
     * @param token 쿠키 값. 쿠키가 없으면 null
     * @return 쿠키가 없거나 위조, 다른 대상, 빠진 클레임, 만료면 빈 값. 문서가 모두 같은 401이라 이유를 나누지 않는다
     */
    public Optional<Verified> verify(String token, Instant now) {
        if (token == null) {
            return Optional.empty();
        }
        try {
            SignedJWT jwt = SignedJWT.parse(token);
            // MACVerifier는 HS384, HS512도 같은 키로 검증하므로 알고리즘을 따로 본다(AccessTokenVerifier와 같다).
            if (!JWSAlgorithm.HS256.equals(jwt.getHeader().getAlgorithm()) || !jwt.verify(macVerifier)) {
                return Optional.empty();
            }
            return toVerified(jwt.getJWTClaimsSet()).filter(verified -> !verified.isExpiredAt(now));
        } catch (ParseException | JOSEException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** auth_version은 정수만 받는다. getLongClaim은 1.5를 1로 내린다(PR #32 2차 리뷰). sub가 UUID가 아니면 IllegalArgumentException이다. */
    private static Optional<Verified> toVerified(JWTClaimsSet claims) {
        if (!AccessTokenIssuer.ISSUER.equals(claims.getIssuer()) || !claims.getAudience().contains(AUDIENCE)
                || claims.getSubject() == null || claims.getExpirationTime() == null
                || !(claims.getClaim(AccessTokenIssuer.AUTH_VERSION) instanceof Long authVersion)) {
            return Optional.empty();
        }
        return Optional.of(new Verified(UUID.fromString(claims.getSubject()), authVersion, claims.getExpirationTime().toInstant()));
    }

    public record Issued(String value, Instant expiresAt) {

        /** 기본 toString은 토큰 원문을 찍는다 (docs/code-guide.md "9. 로그"). */
        @Override
        public String toString() {
            return "Issued[value=<hidden>, expiresAt=" + expiresAt + "]";
        }
    }

    public record Verified(UUID accountId, long authVersion, Instant expiresAt) {

        /** 만료 정각부터 쓸 수 없다(RFC 7519 4.1.4). 계정 잠금을 기다린 뒤 다시 볼 때도 쓴다. */
        public boolean isExpiredAt(Instant now) {
            return !now.isBefore(expiresAt);
        }
    }
}
