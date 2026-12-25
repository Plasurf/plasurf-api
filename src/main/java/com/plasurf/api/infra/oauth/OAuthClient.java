package com.plasurf.api.infra.oauth;

/**
 * 공급자 하나와의 통신. 공급자 하나가 구현 하나다. 앱에 구현이 없는 공급자는 시작이 503이다.
 * 근거: plasurf-docs design/api/authentication.md "콜백 처리 규칙"
 *
 * 주의: 구현은 state, 코드, 외부 식별자, 공급자의 오류 설명을 로그와 예외 메시지에 넣지 않는다.
 */
public interface OAuthClient {

    OAuthProvider provider();

    /** 쓰지 않으면 인증 시도의 pkce_verifier 칸이 NULL이다. */
    boolean usesPkce();

    /** 쓰지 않으면 인증 시도의 oidc_nonce_hash 칸이 NULL이다. */
    boolean usesNonce();

    /** 브라우저가 열 공급자 인증 URL */
    String authorizationUrl(AuthorizationParameters parameters);

    /**
     * 인증 코드를 교환해 외부 식별자를 확인한다. 부르는 쪽은 DB 연결을 쥐지 않고 부른다.
     * 연결 실패, 시간 초과, 5xx, 429, 동시 수 초과는 {@link OAuthIdentification.Unavailable}, 그 밖의 거절과 응답 검증 실패는
     * {@link OAuthIdentification.Rejected}다.
     */
    OAuthIdentification identify(CodeExchange exchange);

    /**
     * @param codeChallenge PKCE S256 챌린지. 쓰지 않으면 null
     * @param nonce 쓰지 않으면 null
     */
    record AuthorizationParameters(String state, String redirectUri, String codeChallenge, String nonce) {

        @Override
        public String toString() {
            return "AuthorizationParameters[<hidden>]";
        }
    }

    /**
     * @param codeVerifier 쓰지 않으면 null
     * @param nonceHash RandomToken.hashOf(nonce). DB에는 해시만 있어 구현은 ID 토큰의 nonce를 해시해 비교한다. 쓰지 않으면 null
     */
    record CodeExchange(String code, String state, String redirectUri, String codeVerifier, byte[] nonceHash) {

        @Override
        public String toString() {
            return "CodeExchange[<hidden>]";
        }
    }
}
