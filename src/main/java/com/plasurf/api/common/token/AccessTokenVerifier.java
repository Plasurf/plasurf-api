package com.plasurf.api.common.token;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.text.ParseException;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * 회원 Access JWT의 서명, 알고리즘, 발급자, 대상, 만료를 확인하고 클레임을 꺼낸다. 계정과 프로필 상태는 여기서 보지 않는다.
 *
 * 근거: plasurf-docs design/authentication.md "회원 세션과 갱신" 1 (HS256, iss, aud, 최대 5분),
 *       design/api/README.md "세션 오류와 재시도" (plasurf-docs PR #4: 만료만 ACCESS_TOKEN_EXPIRED, 나머지는 AUTHENTICATION_REQUIRED)
 * 순서가 중요하다: 서명, 발급자, 대상, 필수 클레임이 맞은 뒤에만 만료를 본다. 먼저 보면 위조 토큰이나 깨진 토큰에도 "갱신하라"고 답하게 된다.
 * 만료 여유는 두지 않는다. 발급자와 검증자가 같은 서버라 시계 차이가 없다(작업 지시서 D1).
 */
@Component
public class AccessTokenVerifier {

    private final MACVerifier macVerifier;

    public AccessTokenVerifier(AccessTokenKey key) {
        try {
            this.macVerifier = new MACVerifier(key.bytes());
        } catch (JOSEException e) {
            throw new IllegalArgumentException("Access JWT 서명 키를 쓸 수 없다", e);
        }
    }

    /**
     * @param token Authorization 헤더에서 "Bearer "를 뗀 값
     * @throws ApiException 만료만 됐으면 ACCESS_TOKEN_EXPIRED, 그 밖의 모든 불일치는 AUTHENTICATION_REQUIRED
     */
    public VerifiedAccessToken verify(String token, Instant now) {
        JWTClaimsSet claims = signedClaims(token);
        if (!AccessTokenIssuer.ISSUER.equals(claims.getIssuer()) || !claims.getAudience().contains(AccessTokenIssuer.AUDIENCE)) {
            throw required();
        }
        // 필수 클레임을 모두 확인한 뒤에 만료를 본다. 깨진 토큰은 갱신해도 쓸 수 없어 EXPIRED로 답하면 안 된다(PR #32 리뷰).
        Date expiresAt = claims.getExpirationTime();
        if (expiresAt == null) {
            throw required();
        }
        VerifiedAccessToken verified = requiredClaims(claims);
        // RFC 7519 4.1.4: exp와 같거나 지난 시각에는 받지 않는다.
        if (!now.isBefore(expiresAt.toInstant())) {
            throw new ApiException(ErrorCode.ACCESS_TOKEN_EXPIRED);
        }
        return verified;
    }

    /**
     * sub, sid, profile_id는 UUID 문자열, auth_version은 정수여야 한다. 빠졌거나 타입이 다르면 AUTHENTICATION_REQUIRED.
     * auth_version은 원본 값의 타입을 본다. getLongClaim은 Number를 longValue()로 내려 1.5를 1로 받는다(PR #32 2차 리뷰).
     * Nimbus는 JSON 정수를 Long으로 읽고, 소수나 long 범위를 넘는 수는 Long이 아닌 타입으로 읽는다.
     */
    private static VerifiedAccessToken requiredClaims(JWTClaimsSet claims) {
        try {
            Object authVersion = claims.getClaim(AccessTokenIssuer.AUTH_VERSION);
            if (!(authVersion instanceof Long || authVersion instanceof Integer)) {
                throw required();
            }
            return new VerifiedAccessToken(uuid(claims.getSubject()), uuid(claims.getStringClaim(AccessTokenIssuer.SESSION_ID)),
                    uuid(claims.getStringClaim(AccessTokenIssuer.PROFILE_ID)), ((Number) authVersion).longValue());
        } catch (ParseException e) {
            throw required();
        }
    }

    /**
     * 알고리즘을 HS256으로 못박는다. MACVerifier는 HS384, HS512도 같은 키로 검증하므로 헤더의 alg를 따로 보지 않으면 그 토큰도 받는다.
     * alg none이나 암호화 JWT는 SignedJWT.parse가 ParseException으로 거절한다.
     */
    private JWTClaimsSet signedClaims(String token) {
        try {
            SignedJWT jwt = SignedJWT.parse(token);
            if (!JWSAlgorithm.HS256.equals(jwt.getHeader().getAlgorithm()) || !jwt.verify(macVerifier)) {
                throw required();
            }
            return jwt.getJWTClaimsSet();
        } catch (ParseException | JOSEException e) {
            throw required();
        }
    }

    private static UUID uuid(String value) {
        if (value == null) {
            throw required();
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw required();
        }
    }

    /** 예외 메시지는 코드만 담는다(ApiException). 토큰 원문은 어디에도 넣지 않는다. */
    private static ApiException required() {
        return new ApiException(ErrorCode.AUTHENTICATION_REQUIRED);
    }

    public record VerifiedAccessToken(UUID accountId, UUID sessionId, UUID profileId, long authVersion) {
    }
}
