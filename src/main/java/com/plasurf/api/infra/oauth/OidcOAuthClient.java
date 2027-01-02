package com.plasurf.api.infra.oauth;

import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.SignedJWT;
import com.plasurf.api.common.token.RandomToken;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.util.UriUtils;

/**
 * OpenID Connect 공급자(구글, 카카오, 네이버). 인증 코드를 토큰 주소에서 ID 토큰으로 바꾸고 sub를 외부 식별자로 쓴다.
 * 공급자마다 다른 것은 {@link Issuer}와 앱 키뿐이다.
 * 근거: plasurf-docs design/external-integrations.md "공급자 호출 제한", design/api/authentication.md "콜백 처리 규칙"
 *
 * ID 토큰의 서명은 확인하지 않는다. 토큰 주소에서 HTTPS로 직접 받아 서버 인증서가 발급자를 확인한다
 * (https://developers.google.com/identity/openid-connect/openid-connect#obtainuserinfo). 카카오와 네이버도 같이 다룬다.
 *
 * 주의: 로그에는 공급자와 우리가 정한 실패 종류만 남긴다. 파싱 예외의 메시지와 공급자가 준 문자열에는 토큰, 코드, 비밀이 섞일 수 있다.
 */
@Slf4j
class OidcOAuthClient implements OAuthClient {

    /**
     * 주소와 발급자. 설정으로 바꾸지 못한다. 토큰 주소를 바꿀 수 있으면 클라이언트 비밀이 다른 곳으로 갈 수 있다.
     * 근거: https://accounts.google.com/.well-known/openid-configuration,
     *       https://kauth.kakao.com/.well-known/openid-configuration (2026-12-25),
     *       https://nid.naver.com/.well-known/openid-configuration (2027-01-01)
     * 네이버의 OAuth 2.0 주소 /oauth2.0/... 와 섞어 쓰지 않는다. 요청과 응답이 다르다
     * (https://github.com/naver/naveridlogin-API/issues/92).
     */
    record Issuer(OAuthProvider provider, String authorizationEndpoint, URI tokenEndpoint, Set<String> names) {

        static final Issuer GOOGLE = new Issuer(OAuthProvider.GOOGLE, "https://accounts.google.com/o/oauth2/v2/auth",
                URI.create("https://oauth2.googleapis.com/token"),
                Set.of("https://accounts.google.com", "accounts.google.com"));

        static final Issuer KAKAO = new Issuer(OAuthProvider.KAKAO, "https://kauth.kakao.com/oauth/authorize",
                URI.create("https://kauth.kakao.com/oauth/token"), Set.of("https://kauth.kakao.com"));

        static final Issuer NAVER = new Issuer(OAuthProvider.NAVER, "https://nid.naver.com/oauth2/authorize",
                URI.create("https://nid.naver.com/oauth2/token"), Set.of("https://nid.naver.com"));
    }

    record Credentials(String clientId, String clientSecret) {

        @Override
        public String toString() {
            return "Credentials[<hidden>]";
        }
    }

    /** 연결부터 본문 끝까지의 상한. 근거: plasurf-docs design/external-integrations.md "공급자 호출 제한" */
    static final Duration TIMEOUT = Duration.ofSeconds(5);

    /** 인스턴스에서 공급자를 합쳐 동시에 부르는 수. 같은 절 */
    static final int MAX_CONCURRENT = 20;

    /** 응답 본문 하나의 상한. 같은 절 */
    static final int MAX_BYTES = 64 * 1024;

    /** OpenID Connect의 sub 상한 */
    private static final int MAX_SUBJECT_LENGTH = 255;

    /**
     * 카카오의 토큰 발급 한도 초과. 문서에 HTTP 상태가 없어 상태와 상관없이 일시 장애로 본다.
     * 근거: https://developers.kakao.com/docs/en/kakaologin/trouble-shooting
     */
    private static final String KAKAO_RATE_LIMITED = "KOE237";

    private final Issuer issuer;
    private final Credentials credentials;
    private final Semaphore permits;
    private final HttpClient http;
    private final Clock clock;
    private final Duration timeout;

    /** @param permits 모든 공급자가 같은 것을 받는다 */
    OidcOAuthClient(Issuer issuer, Credentials credentials, Semaphore permits, HttpClient http, Clock clock, Duration timeout) {
        this.issuer = issuer;
        this.credentials = credentials;
        this.permits = permits;
        this.http = http;
        this.clock = clock;
        this.timeout = timeout;
    }

    /**
     * HTTP/1.1로 고정하고 리다이렉트를 따라가지 않는다(기본값). 이유: infra/storage/CloudStorageLegalDocuments와 같다.
     * 앱은 다시 시도하지 않는다. JDK HttpClient도 POST는 다시 보내지 않는다.
     */
    static HttpClient newHttpClient() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    }

    @Override
    public OAuthProvider provider() {
        return issuer.provider();
    }

    @Override
    public boolean usesPkce() {
        return true;
    }

    @Override
    public boolean usesNonce() {
        return true;
    }

    /** 이메일 권한은 요청하지 않는다. openid가 있어야 ID 토큰을 준다. */
    @Override
    public String authorizationUrl(AuthorizationParameters parameters) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("client_id", credentials.clientId());
        query.put("redirect_uri", parameters.redirectUri());
        query.put("response_type", "code");
        query.put("scope", "openid");
        query.put("state", parameters.state());
        query.put("nonce", parameters.nonce());
        query.put("code_challenge", parameters.codeChallenge());
        query.put("code_challenge_method", "S256");
        return issuer.authorizationEndpoint() + "?" + query.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + UriUtils.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    @Override
    public OAuthIdentification identify(CodeExchange exchange) {
        if (!permits.tryAcquire()) {
            return report(unavailable("TOO_MANY_CALLS"));
        }
        try {
            return report(identifyWithinTimeout(exchange));
        } finally {
            permits.release();
        }
    }

    /** @param failure 로그에 남길 실패 종류. 성공이면 null */
    private record Attempt(OAuthIdentification identification, String failure) {
    }

    private static Attempt unavailable(String failure) {
        return new Attempt(new OAuthIdentification.Unavailable(), failure);
    }

    private static Attempt rejected(String failure) {
        return new Attempt(new OAuthIdentification.Rejected(), failure);
    }

    /** 요청 스레드에서 남겨야 요청 ID가 붙는다. */
    private OAuthIdentification report(Attempt attempt) {
        if ("INVALID_CLIENT".equals(attempt.failure())) {
            log.error("OAuth 클라이언트 인증에 실패했다. 앱 키 설정을 확인해야 한다: provider={}", provider().code());
        } else if (attempt.failure() != null) {
            log.warn("OAuth 공급자에게 식별자를 확인하지 못했다: provider={} failure={}", provider().code(), attempt.failure());
        }
        return attempt.identification();
    }

    /**
     * 호출 전체를 따로 띄우고 제한 시간까지만 기다린다. 이유: HttpRequest.timeout은 응답 헤더까지만 잰다.
     * 시간이 지나면 인터럽트로 연결을 닫는다.
     */
    private Attempt identifyWithinTimeout(CodeExchange exchange) {
        FutureTask<Attempt> task = new FutureTask<>(() -> exchangeCode(exchange));
        Thread.ofVirtual().name("oauth-token-exchange").start(task);
        try {
            return task.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            return unavailable("TIMEOUT");
        } catch (ExecutionException e) {
            // 연결 실패와 끊긴 본문은 IOException이다.
            String kind = e.getCause().getClass().getSimpleName();
            return e.getCause() instanceof IOException ? unavailable(kind) : rejected(kind);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            task.cancel(true);
            return unavailable("INTERRUPTED");
        }
    }

    private Attempt exchangeCode(CodeExchange exchange) throws IOException, InterruptedException {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", exchange.code());
        form.put("redirect_uri", exchange.redirectUri());
        form.put("client_id", credentials.clientId());
        form.put("client_secret", credentials.clientSecret());
        form.put("code_verifier", exchange.codeVerifier());
        HttpRequest request = HttpRequest.newBuilder(issuer.tokenEndpoint())
                .header("Content-Type", "application/x-www-form-urlencoded;charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(form.entrySet().stream()
                        .map(entry -> entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                        .collect(Collectors.joining("&"))))
                .build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        // 본문을 다 읽지 않고 닫으면 연결이 끊긴다. 상태만으로 판정이 끝나는 응답과 상한을 넘는 나머지는 받지 않는다.
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            if (status == 429 || status >= 500) {
                return unavailable("HTTP_" + status);
            }
            if (status >= 300 && status < 400) {
                return rejected("HTTP_" + status);
            }
            // Content-Length는 없거나 틀릴 수 있어 상한보다 한 바이트 더 읽어 본다.
            byte[] content = body.readNBytes(MAX_BYTES + 1);
            if (content.length > MAX_BYTES) {
                return rejected("TOO_LARGE");
            }
            String json = new String(content, StandardCharsets.UTF_8);
            return status == 200 ? verify(json, exchange.nonceHash()) : refusal(status, json);
        }
    }

    private static Attempt refusal(int status, String json) {
        Map<String, Object> error;
        try {
            error = JSONObjectUtils.parse(json);
        } catch (ParseException e) {
            return rejected("HTTP_" + status);
        }
        if (error == null) {
            return rejected("HTTP_" + status);
        }
        if (KAKAO_RATE_LIMITED.equals(error.get("error_code"))) {
            return unavailable("RATE_LIMITED");
        }
        return rejected("invalid_client".equals(error.get("error")) ? "INVALID_CLIENT" : "HTTP_" + status);
    }

    /** ID 토큰의 iss, aud, exp, nonce, sub를 확인한다. aud는 우리 client_id 하나인 문자열만 받는다. */
    private Attempt verify(String json, byte[] nonceHash) {
        Map<String, Object> claims;
        try {
            Map<String, Object> response = JSONObjectUtils.parse(json);
            if (response == null || !(response.get("id_token") instanceof String idToken)) {
                return rejected("NO_ID_TOKEN");
            }
            claims = SignedJWT.parse(idToken).getPayload().toJSONObject();
        } catch (ParseException e) {
            return rejected("MALFORMED_RESPONSE");
        }
        if (claims == null) {
            return rejected("MALFORMED_RESPONSE");
        }
        // Set.of는 contains(null)에서 예외를 던져 타입을 먼저 본다.
        if (!(claims.get("iss") instanceof String iss) || !issuer.names().contains(iss)) {
            return rejected("ID_TOKEN_ISS");
        }
        if (!credentials.clientId().equals(claims.get("aud"))) {
            return rejected("ID_TOKEN_AUD");
        }
        // 만료 시각과 같으면 만료다.
        if (!(claims.get("exp") instanceof Number exp) || exp.longValue() <= clock.instant().getEpochSecond()) {
            return rejected("ID_TOKEN_EXP");
        }
        if (!(claims.get("nonce") instanceof String nonce) || !MessageDigest.isEqual(RandomToken.hashOf(nonce), nonceHash)) {
            return rejected("ID_TOKEN_NONCE");
        }
        if (!(claims.get("sub") instanceof String subject) || subject.isBlank() || subject.length() > MAX_SUBJECT_LENGTH) {
            return rejected("ID_TOKEN_SUB");
        }
        return new Attempt(new OAuthIdentification.Identified(subject), null);
    }
}
