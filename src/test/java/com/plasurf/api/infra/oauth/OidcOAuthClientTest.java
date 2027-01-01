package com.plasurf.api.infra.oauth;

import static com.plasurf.api.support.FakeStorageServer.respond;
import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jose.util.JSONObjectUtils;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.infra.oauth.OAuthClient.AuthorizationParameters;
import com.plasurf.api.infra.oauth.OAuthClient.CodeExchange;
import com.plasurf.api.infra.oauth.OAuthIdentification.Identified;
import com.plasurf.api.infra.oauth.OAuthIdentification.Rejected;
import com.plasurf.api.infra.oauth.OAuthIdentification.Unavailable;
import com.plasurf.api.infra.oauth.OidcOAuthClient.Credentials;
import com.plasurf.api.infra.oauth.OidcOAuthClient.Issuer;
import com.plasurf.api.support.FakeStorageServer;
import com.plasurf.api.support.LogCheck;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * 기준: plasurf-docs design/external-integrations.md "공급자 호출 제한", design/api/authentication.md "콜백 처리 규칙".
 * 로컬 가짜 토큰 주소로 시험한다. 실제 구글, 카카오, 네이버와의 호출은 여기서 확인하지 못한다.
 */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("OpenID Connect 공급자 호출")
class OidcOAuthClientTest {

    private static final Instant NOW = Instant.parse("2026-12-25T03:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    /** 시간 제한에 걸리면 안 되는 테스트의 값 */
    private static final Duration LONG = OidcOAuthClient.TIMEOUT;
    private static final Duration SHORT = Duration.ofSeconds(1);

    private static final String CLIENT_ID = "client-id-7f3a";
    private static final String SECRET = "secret-b81c+/=& x";
    private static final String CODE = "code-55e2+/=&";
    private static final String VERIFIER = "verifier-90ad";
    private static final String NONCE = "nonce-c4d1";
    private static final String SUBJECT = "subject-6e0b";
    private static final String REDIRECT = "http://127.0.0.1:8080/api/v1/auth/oauth/google/callback";

    private final FakeStorageServer server = new FakeStorageServer();
    private final Semaphore permits = new Semaphore(OidcOAuthClient.MAX_CONCURRENT);

    @AfterEach
    void stopServer() {
        server.close();
    }

    @Test
    @DisplayName("코드를 폼으로 보내고 ID 토큰의 sub를 식별자로 돌려준다")
    void identifies() {
        AtomicReference<String> line = new AtomicReference<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        AtomicReference<String> sent = new AtomicReference<>();
        server.behave(exchange -> {
            line.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            sent.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(200, tokenResponse(claims -> { })).handle(exchange);
        });

        OAuthIdentification result = client().identify(exchange());

        assertThat(result).isEqualTo(new Identified(SUBJECT));
        assertThat(line.get()).isEqualTo("POST /token");
        assertThat(contentType.get()).isEqualTo("application/x-www-form-urlencoded;charset=utf-8");
        assertThat(form(sent.get()).equals(Map.of("grant_type", "authorization_code", "code", CODE, "redirect_uri", REDIRECT,
                "client_id", CLIENT_ID, "client_secret", SECRET, "code_verifier", VERIFIER))).as("보낸 폼").isTrue();
    }

    @Test
    @DisplayName("인증 URL은 openid 범위와 nonce, PKCE S256을 싣고 값을 모두 인코딩한다")
    void buildsAuthorizationUrl() {
        OidcOAuthClient client = new OidcOAuthClient(Issuer.GOOGLE, new Credentials("id &=", SECRET), permits,
                OidcOAuthClient.newHttpClient(), CLOCK, LONG);

        String url = client.authorizationUrl(new AuthorizationParameters("st+ate", REDIRECT, "challenge", NONCE));

        assertThat(url).isEqualTo("https://accounts.google.com/o/oauth2/v2/auth?client_id=id%20%26%3D"
                + "&redirect_uri=http%3A%2F%2F127.0.0.1%3A8080%2Fapi%2Fv1%2Fauth%2Foauth%2Fgoogle%2Fcallback"
                + "&response_type=code&scope=openid&state=st%2Bate&nonce=" + NONCE
                + "&code_challenge=challenge&code_challenge_method=S256");
        assertThat(client.provider()).isEqualTo(OAuthProvider.GOOGLE);
        assertThat(client.usesPkce()).isTrue();
        assertThat(client.usesNonce()).isTrue();
    }

    /** 기준: 공급자 공개 설정(.well-known/openid-configuration, 구글과 카카오는 2026-12-25, 네이버는 2027-01-01) */
    @Test
    @DisplayName("구글, 카카오, 네이버의 주소와 발급자")
    void usesProviderAddresses() {
        assertThat(Issuer.GOOGLE).isEqualTo(new Issuer(OAuthProvider.GOOGLE, "https://accounts.google.com/o/oauth2/v2/auth",
                URI.create("https://oauth2.googleapis.com/token"),
                Set.of("https://accounts.google.com", "accounts.google.com")));
        assertThat(Issuer.KAKAO).isEqualTo(new Issuer(OAuthProvider.KAKAO, "https://kauth.kakao.com/oauth/authorize",
                URI.create("https://kauth.kakao.com/oauth/token"), Set.of("https://kauth.kakao.com")));
        assertThat(Issuer.NAVER).isEqualTo(new Issuer(OAuthProvider.NAVER, "https://nid.naver.com/oauth2/authorize",
                URI.create("https://nid.naver.com/oauth2/token"), Set.of("https://nid.naver.com")));
    }

    @Test
    @DisplayName("네이버는 네이버 발급자의 ID 토큰만 받고 다른 공급자의 iss는 거절이다")
    void acceptsOnlyNaverIssuer() {
        OidcOAuthClient naver = new OidcOAuthClient(new Issuer(OAuthProvider.NAVER, Issuer.NAVER.authorizationEndpoint(),
                URI.create(server.baseUrl() + "/token"), Issuer.NAVER.names()), new Credentials(CLIENT_ID, SECRET), permits,
                OidcOAuthClient.newHttpClient(), CLOCK, LONG);
        server.behave(respond(200, tokenResponse(claims -> claims.put("iss", "https://nid.naver.com"))));

        assertThat(naver.identify(exchange())).isEqualTo(new Identified(SUBJECT));

        for (String other : List.of("https://accounts.google.com", "accounts.google.com", "https://kauth.kakao.com")) {
            server.behave(respond(200, tokenResponse(claims -> claims.put("iss", other))));

            assertThat(naver.identify(exchange())).as(other).isEqualTo(new Rejected());
        }
    }

    @Test
    @DisplayName("발급자 이름이 여럿이면 어느 것이든 받고, exp는 지금보다 1초라도 뒤면 받는다. sub는 255자까지다")
    void acceptsBoundaries() {
        for (Consumer<Map<String, Object>> change : List.<Consumer<Map<String, Object>>>of(
                claims -> claims.put("iss", "issuer.test"),
                claims -> claims.put("exp", NOW.getEpochSecond() + 1),
                claims -> claims.put("sub", "a".repeat(255)))) {
            server.behave(respond(200, tokenResponse(change)));

            assertThat(client().identify(exchange())).isInstanceOf(Identified.class);
        }
    }

    @Test
    @DisplayName("ID 토큰의 iss, aud, exp, nonce, sub가 틀리거나 없으면 거절이다")
    void rejectsBadClaims() {
        Map<String, Consumer<Map<String, Object>>> changes = new LinkedHashMap<>();
        changes.put("다른 iss", claims -> claims.put("iss", "https://evil.test"));
        changes.put("iss 없음", claims -> claims.remove("iss"));
        changes.put("iss가 숫자", claims -> claims.put("iss", 1));
        changes.put("다른 aud", claims -> claims.put("aud", "other"));
        changes.put("aud 여러 개", claims -> claims.put("aud", List.of(CLIENT_ID, "other")));
        changes.put("aud가 배열", claims -> claims.put("aud", List.of(CLIENT_ID)));
        changes.put("aud 없음", claims -> claims.remove("aud"));
        changes.put("exp가 지금", claims -> claims.put("exp", NOW.getEpochSecond()));
        changes.put("exp 지남", claims -> claims.put("exp", NOW.getEpochSecond() - 1));
        changes.put("exp 없음", claims -> claims.remove("exp"));
        changes.put("exp가 문자열", claims -> claims.put("exp", "9999999999"));
        changes.put("다른 nonce", claims -> claims.put("nonce", "other"));
        changes.put("nonce 없음", claims -> claims.remove("nonce"));
        changes.put("sub 없음", claims -> claims.remove("sub"));
        changes.put("빈 sub", claims -> claims.put("sub", " "));
        changes.put("긴 sub", claims -> claims.put("sub", "a".repeat(256)));
        changes.put("sub가 숫자", claims -> claims.put("sub", 12345));

        changes.forEach((name, change) -> {
            server.behave(respond(200, tokenResponse(change)));

            assertThat(client().identify(exchange())).as(name).isEqualTo(new Rejected());
        });
    }

    @Test
    @DisplayName("200인데 JSON이 아니거나 ID 토큰을 읽을 수 없으면 거절이다")
    void rejectsMalformedResponse() {
        String header = Base64URL.encode("{\"alg\":\"RS256\"}").toString();
        for (String body : List.of("", "not json " + SECRET, "null", "[]", "{}", "{\"id_token\":1}", "{\"id_token\":\"a.b\"}",
                "{\"id_token\":\"" + header + "." + Base64URL.encode("not json") + ".c2ln\"}",
                "{\"id_token\":\"" + header + "." + Base64URL.encode("null") + ".c2ln\"}",
                "{\"id_token\":\"" + Base64URL.encode("{\"alg\":\"none\"}") + "." + Base64URL.encode("{}") + ".\"}")) {
            server.behave(respond(200, body.getBytes(StandardCharsets.UTF_8)));

            assertThat(client().identify(exchange())).as(body).isEqualTo(new Rejected());
        }
    }

    @Test
    @DisplayName("429와 5xx는 일시 장애, 그 밖의 4xx와 200이 아닌 2xx는 거절이다")
    void classifiesStatus() {
        Map<Integer, OAuthIdentification> expected = new LinkedHashMap<>();
        for (int status : List.of(429, 500, 502, 503)) {
            expected.put(status, new Unavailable());
        }
        for (int status : List.of(201, 400, 401, 403, 404)) {
            expected.put(status, new Rejected());
        }

        expected.forEach((status, result) -> {
            server.behave(respond(status, "{\"error\":\"invalid_grant\"}".getBytes(StandardCharsets.UTF_8)));

            assertThat(client().identify(exchange())).as("HTTP " + status).isEqualTo(result);
        });
    }

    @Test
    @DisplayName("invalid_client만 ERROR이고 다른 거절은 WARN이다. 카카오의 KOE237은 상태와 상관없이 일시 장애다")
    void readsErrorBody(CapturedOutput output) {
        server.behave(respond(401, "{\"error\":\"invalid_client\"}".getBytes(StandardCharsets.UTF_8)));
        LogCheck invalidClient = LogCheck.fromNow(output);
        assertThat(client().identify(exchange())).isEqualTo(new Rejected());
        invalidClient.hasLines(1, "ERROR", "provider=google");

        server.behave(respond(400, "{\"error\":\"invalid_grant\",\"error_description\":\"described-31f\"}"
                .getBytes(StandardCharsets.UTF_8)));
        LogCheck invalidGrant = LogCheck.fromNow(output);
        assertThat(client().identify(exchange())).isEqualTo(new Rejected());
        invalidGrant.hasLines(1, "WARN", "provider=google", "HTTP_400").hasLines(0, "ERROR")
                .lacks("공급자의 오류 값", "invalid_grant").lacks("공급자의 오류 설명", "described-31f");

        server.behave(respond(400, "{\"error\":\"invalid_request\",\"error_code\":\"KOE237\"}".getBytes(StandardCharsets.UTF_8)));
        assertThat(client().identify(exchange())).isEqualTo(new Unavailable());
    }

    @Test
    @DisplayName("다른 주소로 보내도 따라가지 않고 거절이다")
    void doesNotFollowRedirect() {
        AtomicBoolean followed = new AtomicBoolean();
        for (int status : List.of(302, 307)) {
            server.behave(exchange -> {
                if (exchange.getRequestURI().getPath().equals("/elsewhere")) {
                    followed.set(true);
                }
                exchange.getResponseHeaders().set("Location", server.baseUrl() + "/elsewhere");
                exchange.sendResponseHeaders(status, -1);
            });

            assertThat(client().identify(exchange())).isEqualTo(new Rejected());
        }
        assertThat(followed).isFalse();
    }

    /** 끝나지 않는 본문을 보내, 다 받은 뒤가 아니라 받는 도중에 끊는지 본다. 다 받으려 하면 시간 초과로 일시 장애가 된다. */
    @Test
    @DisplayName("본문은 64KiB까지 받고, 한 바이트라도 넘으면 다 받지 않고 거절이다")
    void limitsSize() {
        server.behave(respond(200, padded(64 * 1024)));
        OAuthIdentification atLimit = client().identify(exchange());
        server.behave(respond(200, padded(64 * 1024 + 1)));
        OAuthIdentification over = client().identify(exchange());
        server.behave(server.endlessBody());
        OAuthIdentification endless = client().identify(exchange());

        assertThat(atLimit).isEqualTo(new Identified(SUBJECT));
        assertThat(over).isEqualTo(new Rejected());
        assertThat(endless).isEqualTo(new Rejected());
    }

    @Test
    @DisplayName("접속하지 못하거나 응답이나 본문이 도중에 끊기면 일시 장애다")
    void reportsBrokenConnection() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        assertThat(client("http://127.0.0.1:" + closedPort + "/token", LONG).identify(exchange())).isEqualTo(new Unavailable());

        for (String response : List.of("", "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n{\"id",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n64\r\n{\"id")) {
            try (RawServer raw = new RawServer(response)) {
                assertThat(client(raw.url(), LONG).identify(exchange())).as(response).isEqualTo(new Unavailable());
            }
        }
    }

    @Test
    @DisplayName("응답을 시작하지 않거나 본문 도중에 멈추면 제한 시간에 끊고 일시 장애다")
    void cutsHangingResponse() {
        for (FakeStorageServer.Behavior behavior : List.of(server.hang(), server.hangInBody(new byte[100]),
                server.hangInBody(400, new byte[100]))) {
            server.behave(behavior);
            OidcOAuthClient client = client(server.baseUrl() + "/token", SHORT);
            long started = System.nanoTime();

            // 시간 제한이 없어지면 끝없이 걸리므로 밖에서 한 번 더 끊는다.
            OAuthIdentification result = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                    Duration.ofSeconds(8), () -> client.identify(exchange()));

            assertThat(result).isEqualTo(new Unavailable());
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(SHORT);
        }
        assertThat(permits.availablePermits()).isEqualTo(OidcOAuthClient.MAX_CONCURRENT);
    }

    @Test
    @DisplayName("두 공급자를 합쳐 20건이 호출 중이면 다음은 기다리지 않고 일시 장애이고, 끝나면 다시 받는다")
    void limitsConcurrentCalls() throws Exception {
        CountDownLatch arrived = new CountDownLatch(20);
        CountDownLatch open = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        server.behave(exchange -> {
            requests.incrementAndGet();
            arrived.countDown();
            try {
                open.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(503, new byte[0]).handle(exchange);
        });
        OidcOAuthClient google = client();
        OidcOAuthClient kakao = new OidcOAuthClient(issuer(OAuthProvider.KAKAO, server.baseUrl() + "/token"),
                new Credentials(CLIENT_ID, SECRET), permits, OidcOAuthClient.newHttpClient(), CLOCK, LONG);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<OAuthIdentification>> calling = new ArrayList<>();
            OAuthIdentification over;
            long waited;
            try {
                for (int i = 0; i < 20; i++) {
                    OidcOAuthClient client = i % 2 == 0 ? google : kakao;
                    calling.add(pool.submit(() -> client.identify(exchange())));
                }
                assertThat(arrived.await(4, TimeUnit.SECONDS)).as("20개가 모두 공급자에 닿았다").isTrue();
                long started = System.nanoTime();
                over = kakao.identify(exchange());
                waited = System.nanoTime() - started;
            } finally {
                open.countDown();
            }

            assertThat(over).isEqualTo(new Unavailable());
            assertThat(Duration.ofNanos(waited)).isLessThan(Duration.ofSeconds(1));
            for (Future<OAuthIdentification> call : calling) {
                call.get(10, TimeUnit.SECONDS);
            }
        }
        assertThat(requests).hasValue(20);
        server.behave(respond(200, tokenResponse(claims -> { })));
        assertThat(google.identify(exchange())).isEqualTo(new Identified(SUBJECT));
    }

    @Test
    @DisplayName("성공, 거절, 연결 실패, 시간 초과 뒤에 자리를 돌려준다")
    void releasesPermit() throws Exception {
        server.behave(respond(200, tokenResponse(claims -> { })));
        client().identify(exchange());
        server.behave(respond(400, new byte[0]));
        client().identify(exchange());
        try (RawServer raw = new RawServer("")) {
            client(raw.url(), LONG).identify(exchange());
        }
        server.behave(server.hang());
        client(server.baseUrl() + "/token", SHORT).identify(exchange());

        assertThat(permits.availablePermits()).isEqualTo(OidcOAuthClient.MAX_CONCURRENT);
    }

    @Test
    @DisplayName("호출 중 예외가 나도 자리를 돌려주고 거절이다")
    void releasesPermitAfterException() {
        // 코드가 없으면 폼을 만들다가 예외가 난다.
        OAuthIdentification result = client().identify(new CodeExchange(null, "state", REDIRECT, VERIFIER, new byte[0]));

        assertThat(result).isEqualTo(new Rejected());
        assertThat(permits.availablePermits()).isEqualTo(OidcOAuthClient.MAX_CONCURRENT);
    }

    /** JDK HttpClient는 POST를 다시 보내지 않는다. 서버가 닫은 보관 연결 때문에 다음 로그인이 실패하지 않는지 본다. */
    @Test
    @DisplayName("서버가 보관 중이던 연결을 닫아도 다음 호출은 성공한다")
    void survivesClosedKeptConnection() throws Exception {
        byte[] body = tokenResponse(claims -> { });
        String response = "HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\n\r\n"
                + new String(body, StandardCharsets.UTF_8);
        try (RawServer raw = new RawServer(response)) {
            OidcOAuthClient client = client(raw.url(), LONG);
            for (int i = 0; i < 5; i++) {
                assertThat(client.identify(exchange())).as("호출 " + i).isEqualTo(new Identified(SUBJECT));
                assertThat(raw.awaitClosed()).as("서버가 연결을 닫았다").isTrue();
            }
        }
    }

    @Test
    @DisplayName("성공과 실패의 로그, 값 객체의 문자열에 비밀, 코드, 검증값, 토큰, 식별자가 없다")
    void hidesSecrets(CapturedOutput output) {
        byte[] success = tokenResponse(claims -> { });
        String idToken = new String(success, StandardCharsets.UTF_8).split("\"")[3];
        LogCheck log = LogCheck.fromNow(output);
        server.behave(respond(200, success));
        client().identify(exchange());
        server.behave(respond(200, tokenResponse(claims -> claims.put("aud", "other"))));
        client().identify(exchange());
        server.behave(respond(200, ("{\"id_token\":\"" + SECRET + CODE + "\"}").getBytes(StandardCharsets.UTF_8)));
        client().identify(exchange());
        server.behave(respond(200, (SECRET + CODE).getBytes(StandardCharsets.UTF_8)));
        client().identify(exchange());

        String values = new Credentials(CLIENT_ID, SECRET).toString() + exchange() + client().identify(exchange());

        log.has("MALFORMED_RESPONSE").lacks("클라이언트 비밀", SECRET).lacks("코드", CODE).lacks("검증값", VERIFIER)
                .lacks("nonce", NONCE).lacks("토큰", idToken.substring(idToken.indexOf('.') + 1)).lacks("식별자", SUBJECT);
        assertThat(values.contains(SECRET) || values.contains(CODE) || values.contains(VERIFIER)).as("toString").isFalse();
    }

    private OidcOAuthClient client() {
        return client(server.baseUrl() + "/token", LONG);
    }

    private OidcOAuthClient client(String tokenUrl, Duration timeout) {
        return new OidcOAuthClient(issuer(OAuthProvider.GOOGLE, tokenUrl), new Credentials(CLIENT_ID, SECRET), permits,
                OidcOAuthClient.newHttpClient(), CLOCK, timeout);
    }

    private static Issuer issuer(OAuthProvider provider, String tokenUrl) {
        return new Issuer(provider, "https://provider.test/authorize", URI.create(tokenUrl),
                Set.of("https://issuer.test", "issuer.test"));
    }

    private static CodeExchange exchange() {
        return new CodeExchange(CODE, "state", REDIRECT, VERIFIER, RandomToken.hashOf(NONCE));
    }

    /** 서명은 확인하지 않으므로 아무 값이나 붙인다. */
    private static byte[] tokenResponse(Consumer<Map<String, Object>> change) {
        Map<String, Object> claims = new HashMap<>(Map.of("iss", "https://issuer.test", "aud", CLIENT_ID,
                "exp", NOW.getEpochSecond() + 3600, "nonce", NONCE, "sub", SUBJECT));
        change.accept(claims);
        String idToken = Base64URL.encode("{\"alg\":\"RS256\"}") + "."
                + Base64URL.encode(JSONObjectUtils.toJSONString(claims)) + ".c2ln";
        return ("{\"id_token\":\"" + idToken + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    /** 정상 응답 뒤를 공백으로 채워 정확히 size바이트로 만든다. */
    private static byte[] padded(int size) {
        byte[] response = tokenResponse(claims -> { });
        byte[] body = Arrays.copyOf(response, size);
        Arrays.fill(body, response.length, size, (byte) ' ');
        return body;
    }

    private static Map<String, String> form(String body) {
        return Arrays.stream(body.split("&")).map(pair -> pair.split("=", 2))
                .collect(Collectors.toMap(pair -> pair[0], pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
    }

    /**
     * 요청 하나를 읽고 정해 둔 바이트를 그대로 보낸 뒤 연결을 닫는 서버. 끊긴 본문과, 알리지 않고 닫는 keep-alive 연결은
     * HttpServer로 만들 수 없어 따로 둔다.
     */
    private static final class RawServer implements AutoCloseable {

        private final ServerSocket socket;
        private final Semaphore closed = new Semaphore(0);

        RawServer(String response) throws IOException {
            socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                while (!socket.isClosed()) {
                    try (Socket connection = socket.accept()) {
                        readRequest(connection.getInputStream());
                        OutputStream out = connection.getOutputStream();
                        out.write(response.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    } catch (IOException e) {
                        // 닫는 중이다.
                    }
                    closed.release();
                }
            });
        }

        private static void readRequest(InputStream in) throws IOException {
            StringBuilder head = new StringBuilder();
            while (head.indexOf("\r\n\r\n") < 0) {
                int next = in.read();
                if (next < 0) {
                    return;
                }
                head.append((char) next);
            }
            String length = head.toString().toLowerCase().split("content-length:")[1].split("\r\n")[0].strip();
            in.readNBytes(Integer.parseInt(length));
        }

        String url() {
            return "http://127.0.0.1:" + socket.getLocalPort() + "/token";
        }

        boolean awaitClosed() throws InterruptedException {
            return closed.tryAcquire(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
