package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.common.web.RequestIdFilter;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.cors.DefaultCorsProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 가입 세션 시작을 실제 서버와 DB로 확인한다.
 * 기준: plasurf-docs design/api/openapi/member/signup.yaml startSignup, design/api/authentication.md "가입 세션 시작",
 *       infrastructure/deployment.md "쿠키와 요청 출처 검증", "회원 API의 CORS와 쿠키"
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "plasurf.allowed-origins=" + SignupSessionControllerTest.ALLOWED_ORIGIN,
            // Spring CORS 처리기의 DEBUG 로그에도 Origin 원문이 남지 않는지 보려고 켠다.
            "logging.level.org.springframework.web.cors=DEBUG"
        })
@Import({PostgresTestDatabase.class, SignupSessionControllerTest.FixedClock.class})
@DisplayName("가입 세션 시작")
class SignupSessionControllerTest {

    static final String ALLOWED_ORIGIN = "http://web.test";
    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String PATH = "/api/v1/signup-sessions";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    // 컨테이너를 다른 테스트 클래스와 같이 쓰므로 만든 행을 남기지 않는다. DatabaseConnectionTest는 빈 테이블을 기대한다.
    @BeforeEach
    void clearBefore() {
        jdbc.update("DELETE FROM signup_sessions");
    }

    @AfterEach
    void clearAfter() {
        jdbc.update("DELETE FROM signup_sessions");
    }

    @Test
    @DisplayName("허용 출처에서 부르면 201, 만료 시각, 가입 쿠키, 요청 ID, 캐시 금지를 응답한다")
    void startsSession() throws Exception {
        HttpResponse<String> res = send(start(ALLOWED_ORIGIN));

        assertThat(res.statusCode()).isEqualTo(201);
        assertThat(json.readTree(res.body()).get("expiresAt").asString()).isEqualTo("2026-12-10T03:30:00Z");
        assertThat(res.headers().firstValue(RequestIdFilter.HEADER)).hasValueSatisfying(id -> assertThat(id).startsWith("req_"));
        assertThat(res.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(res.headers().firstValue("Access-Control-Allow-Origin")).hasValue(ALLOWED_ORIGIN);
        assertThat(res.headers().firstValue("Access-Control-Allow-Credentials")).hasValue("true");

        List<String> attributes = List.of(signupCookie(res).split("; "));
        assertThat(attributes.getFirst()).matches("plasurf_signup=[A-Za-z0-9_-]{43}");
        assertThat(attributes).contains("Path=/api/v1", "HttpOnly", "Secure", "SameSite=Lax", "Max-Age=1800");
        assertThat(attributes).noneMatch(a -> a.startsWith("Domain"));
    }

    @Test
    @DisplayName("DB에는 쿠키 값의 SHA-256만 저장하고 만료는 고정 시각의 30분 뒤다")
    void storesOnlyTokenHash() throws Exception {
        String token = tokenOf(send(start(ALLOWED_ORIGIN)));

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM signup_sessions");
        assertThat((byte[]) row.get("session_token_hash")).isEqualTo(RandomToken.hashOf(token));
        assertThat(((Timestamp) row.get("created_at")).toInstant()).isEqualTo(NOW);
        assertThat(((Timestamp) row.get("expires_at")).toInstant()).isEqualTo(Instant.parse("2026-12-10T03:30:00Z"));
        assertThat(row.get("provider")).isNull();
        assertThat(row.get("provider_subject")).isNull();
        assertThat(row.get("consumed_at")).isNull();
        // UUIDv7: 버전 자리(13번째 16진수)가 7
        assertThat(row.get("id").toString().charAt(14)).isEqualTo('7');
        assertThat(row.values()).noneMatch(value -> token.equals(String.valueOf(value)));
    }

    /** 기준: 가입을 다시 시작하면 쿠키가 있어도 항상 새 세션을 발급한다(201 "가입 세션과 전용 쿠키를 발급했다"). */
    @Test
    @DisplayName("가입 쿠키가 있어도 다시 부르면 새 행과 새 쿠키를 주고 옛 행은 그대로 둔다")
    void restartIssuesNewSession() throws Exception {
        String first = tokenOf(send(start(ALLOWED_ORIGIN)));
        Map<String, Object> firstRow = jdbc.queryForMap("SELECT * FROM signup_sessions");

        String second = tokenOf(send(start(ALLOWED_ORIGIN).header("Cookie", "plasurf_signup=" + first)));

        assertThat(second).isNotEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM signup_sessions", Long.class)).isEqualTo(2);
        Map<String, Object> firstRowAfter = jdbc.queryForMap("SELECT * FROM signup_sessions WHERE id = ?", firstRow.get("id"));
        // bytea는 byte[]라 Map 비교가 참조 비교가 된다. 해시는 따로 값으로 비교한다.
        assertThat((byte[]) firstRowAfter.remove("session_token_hash")).isEqualTo(RandomToken.hashOf(first));
        firstRow.remove("session_token_hash");
        assertThat(firstRowAfter).isEqualTo(firstRow);
    }

    @Nested
    @DisplayName("요청 출처를 거절하면 403 FORBIDDEN이고 세션을 만들지 않는다")
    class RejectedOrigin {

        @Test
        @DisplayName("Origin 헤더가 없을 때")
        void missingOrigin() throws Exception {
            assertForbidden(send(start(null)));
        }

        @Test
        @DisplayName("다른 출처일 때")
        void otherOrigin() throws Exception {
            HttpResponse<String> res = send(start("http://evil.test"));

            assertForbidden(res);
            assertThat(res.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        }

        @Test
        @DisplayName("허용 출처와 포트만 다를 때")
        void otherPort() throws Exception {
            assertForbidden(send(start(ALLOWED_ORIGIN + ":8080")));
        }

        @Test
        @DisplayName("API 자신의 출처일 때 (CORS 요청이 아니어도 검사한다)")
        void sameOriginAsApi() throws Exception {
            assertForbidden(send(start("http://localhost:" + port)));
        }

        /** 리뷰 지적 확인용 회귀 테스트: 형식이 깨진 Origin도 Spring 기본 403이 아니라 공통 오류 형식이어야 한다. */
        @ParameterizedTest
        @ValueSource(strings = {
            "null", "http://[bad", "not a url",
            // Spring이 Origin을 URI로 읽다 실패하는 값. 기본 처리는 본문 "Invalid CORS request"를 직접 쓴다.
            "http://example.com:abc", "http://exa mple.com", "http://example.com:-1", "http://%zz", "http://a b@evil.example"
        })
        @DisplayName("Origin 형식이 깨졌을 때도 공통 오류 형식이다")
        void malformedOrigin(String origin) throws Exception {
            assertForbidden(send(start(origin)));
        }

        private void assertForbidden(HttpResponse<String> res) throws Exception {
            JsonNode body = json.readTree(res.body());

            assertThat(res.statusCode()).isEqualTo(403);
            assertThat(body.get("code").asString()).isEqualTo("FORBIDDEN");
            assertThat(body.get("message").asString()).isNotBlank();
            assertThat(body.get("requestId").asString()).isEqualTo(res.headers().firstValue(RequestIdFilter.HEADER).orElseThrow());
            assertThat(res.headers().firstValue("Cache-Control")).hasValue("private, no-store");
            assertThat(res.headers().allValues("Set-Cookie")).isEmpty();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM signup_sessions", Long.class)).isZero();
        }
    }

    /** 기준: docs/code-guide.md "9. 로그" (이메일, 인증 비밀을 로그에 남기지 않는다). Origin 헤더에는 무엇이든 담을 수 있다. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("거절한 Origin이 출처 형식이 아니면 preflight와 실제 요청 모두 DEBUG 로그까지 원문을 남기지 않는다")
    void doesNotLogMalformedOrigin(CapturedOutput output) throws Exception {
        assertThat(LoggerFactory.getLogger(DefaultCorsProcessor.class).isDebugEnabled()).isTrue();
        assertThat(send(start("http://evil.example/path?email=leak@example.com")).statusCode()).isEqualTo(403);
        assertThat(send(start("http://user:secret-pw@evil.example")).statusCode()).isEqualTo(403);
        assertThat(send(preflight("http://evil.example/p?email=leak@example.com")).statusCode()).isEqualTo(403);
        assertThat(send(preflight("http://a b@leak@example.com")).statusCode()).isEqualTo(403);

        LogCheck.all(output)
                .lacks("이메일", "leak@example.com")
                .lacks("비밀번호", "secret-pw")
                .has("형식이 아닌 Origin");
    }

    /** 기준: plasurf-docs infrastructure/deployment.md "회원 API의 CORS와 쿠키". 허용 메서드는 더 열려도 실패하도록 전체를 비교한다. */
    @Test
    @DisplayName("허용 출처의 preflight에는 정확한 출처, 허용 메서드, 자격 증명, 노출 헤더, 캐시 시간을 응답한다")
    void preflightFromAllowedOrigin() throws Exception {
        HttpResponse<String> res = send(preflight(ALLOWED_ORIGIN));

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Access-Control-Allow-Origin")).hasValue(ALLOWED_ORIGIN);
        assertThat(res.headers().firstValue("Access-Control-Allow-Credentials")).hasValue("true");
        assertThat(res.headers().firstValue("Access-Control-Allow-Methods")).hasValueSatisfying(v ->
                assertThat(v.split(",\\s*")).containsExactlyInAnyOrder("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE"));
        assertThat(res.headers().firstValue("Access-Control-Expose-Headers")).hasValueSatisfying(v ->
                assertThat(v.split(",\\s*")).contains("X-Request-Id", "Retry-After"));
        assertThat(res.headers().firstValue("Access-Control-Max-Age")).hasValue("600");
    }

    /**
     * 가설: 메서드를 열지 않으면 브라우저가 preflight에서 막혀 요청 자체를 보내지 못한다. PUT을 열기 전 이 테스트의 PUT 네 경로가 모두 403이었다
     * (2026-12-12). 게시글 작성 키 헤더도 같은 이유로 함께 본다.
     * 기준: plasurf-docs infrastructure/deployment.md "회원 API의 CORS와 쿠키"(허용 메서드는 회원 API 계약의 경로가 쓰는 메서드),
     *       Idempotency-Key는 design/api/feed-and-posts.md "장소 게시글 작성", openapi member/posts-and-feeds.yaml createPlacePost
     */
    @ParameterizedTest
    @CsvSource({
        "POST, /places/{id}/posts", "PATCH, /posts/", "PATCH, /me/place-records/", "PUT, /me/follows/", "PUT, /me/close-friends/",
        "PUT, /me/blocks/", "PUT, /me/notifications/{id}/read", "PATCH, /me/profile?", "PUT, /me/default-profile?"
    })
    @DisplayName("게시글 작성과 PATCH, PUT을 쓰는 API의 preflight를 Content-Type, Idempotency-Key 헤더와 함께 허용한다")
    void preflightForWrites(String method, String path) throws Exception {
        String id = "0190d4a2-0000-7000-8000-000000000001";
        HttpResponse<String> res = send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1"
                        + (path.contains("{id}") ? path.replace("{id}", id) : path + id)))
                .header("Origin", ALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", method)
                .header("Access-Control-Request-Headers", "authorization, content-type, idempotency-key")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Access-Control-Allow-Methods")).hasValueSatisfying(v ->
                assertThat(v.split(",\\s*")).contains(method));
        assertThat(res.headers().firstValue("Access-Control-Allow-Headers")).hasValueSatisfying(v ->
                assertThat(v.toLowerCase().split(",\\s*")).contains("content-type", "idempotency-key"));
    }

    @Test
    @DisplayName("허용하지 않은 출처의 preflight에는 CORS 헤더를 붙이지 않는다")
    void preflightFromOtherOrigin() throws Exception {
        HttpResponse<String> res = send(preflight("http://evil.test"));

        assertThat(res.statusCode()).isEqualTo(403);
        assertThat(res.headers().map().keySet()).noneMatch(name -> name.toLowerCase().startsWith("access-control-"));
    }

    /** preflight 거절은 Spring 기본 응답으로 둔다(CorsConfig). 파싱에 실패하는 Origin에서도 500이 나지 않아야 한다. */
    @Test
    @DisplayName("형식이 깨진 Origin의 preflight는 CORS 헤더 없이 403이다")
    void preflightFromMalformedOrigin() throws Exception {
        HttpResponse<String> res = send(preflight("http://example.com:abc"));

        assertThat(res.statusCode()).isEqualTo(403);
        assertThat(res.headers().map().keySet()).noneMatch(name -> name.toLowerCase().startsWith("access-control-"));
    }

    private HttpRequest.Builder start(String origin) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri())
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.noBody());
        return origin == null ? builder : builder.header("Origin", origin);
    }

    private HttpRequest.Builder preflight(String origin) {
        return HttpRequest.newBuilder(uri())
                .header("Origin", origin)
                .header("Access-Control-Request-Method", "POST")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody());
    }

    private String tokenOf(HttpResponse<String> res) {
        assertThat(res.statusCode()).isEqualTo(201);
        return signupCookie(res).split(";")[0].substring("plasurf_signup=".length());
    }

    private static String signupCookie(HttpResponse<String> res) {
        return res.headers().allValues("Set-Cookie").stream()
                .filter(c -> c.startsWith("plasurf_signup="))
                .findFirst().orElseThrow();
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri() {
        return URI.create("http://localhost:" + port + PATH);
    }
}
