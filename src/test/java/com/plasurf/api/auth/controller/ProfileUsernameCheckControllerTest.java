package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 가입 쿠키로 사용자명 사용 가능 여부를 확인한다. 실제 서버와 DB로 확인한다.
 * 기준: plasurf-docs design/api/openapi/member/profiles.yaml checkUsername, design/api/profiles.md "사용자명 사용 가능 여부 확인",
 *       policies/product-policy.md "사용자명 등록·변경과 재사용", design/data-model.md profiles, profile_username_reservations,
 *       infrastructure/deployment.md "쿠키와 요청 출처 검증"
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "plasurf.allowed-origins=" + ProfileUsernameCheckControllerTest.ORIGIN)
@Import({PostgresTestDatabase.class, ProfileUsernameCheckControllerTest.TestBeans.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("사용자명 사용 가능 여부 확인")
class ProfileUsernameCheckControllerTest {

    static final String ORIGIN = "http://web.test";
    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String CHECKS = "/api/v1/profile-username-checks";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @BeforeEach
    void clearBefore() {
        clear();
    }

    @AfterEach
    void clearAfter() {
        clear();
    }

    @Test
    @DisplayName("쓸 수 있는 이름이면 200과 정규화한 이름, available true, 캐시 금지를 응답하고 이름을 선점하지 않는다")
    void available(CapturedOutput output) throws Exception {
        String token = insertSession(NOW.plus(Duration.ofMinutes(25)));
        int logStart = output.getAll().length();

        HttpResponse<String> res = check(token, "Wave_Rider.07");

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
        assertThat(body(res)).isEqualTo(Map.of("normalizedUsername", "wave_rider.07", "available", true));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profile_username_reservations", Long.class)).isZero();
        // 로그에 사용자명 원문이 없다
        assertThat(output.getAll().substring(logStart)).doesNotContainIgnoringCase("wave_rider.07");
    }

    @Nested
    @DisplayName("형식이나 예약어 위반은 400이 아니라 200 available false다")
    class NotAllowed {

        @Test
        @DisplayName("앞뒤 공백은 지우지 않고 형식 위반으로 본다")
        void surroundingSpaces() throws Exception {
            HttpResponse<String> res = check(insertSession(NOW.plus(Duration.ofMinutes(25))), " surfer ");

            assertThat(body(res)).isEqualTo(Map.of("normalizedUsername", " surfer ", "available", false));
        }

        @ParameterizedTest
        @ValueSource(strings = {"", ".surfer", "surf..er", "___", "surf-er", "서퍼"})
        @DisplayName("형식에 맞지 않으면 available false다")
        void malformed(String username) throws Exception {
            HttpResponse<String> res = check(insertSession(NOW.plus(Duration.ofMinutes(25))), username);

            assertThat(body(res).get("available")).isEqualTo(false);
        }

        @Test
        @DisplayName("30자면 available true, 31자면 false다")
        void length() throws Exception {
            String token = insertSession(NOW.plus(Duration.ofMinutes(25)));

            HttpResponse<String> max = check(token, "a".repeat(30));
            HttpResponse<String> over = check(token, "a".repeat(31));

            assertThat(body(max).get("available")).isEqualTo(true);
            assertThat(body(over).get("available")).isEqualTo(false);
        }

        @Test
        @DisplayName("예약어와 정확히 일치하면 false, 포함만 하면 true다")
        void reserved() throws Exception {
            String token = insertSession(NOW.plus(Duration.ofMinutes(25)));

            HttpResponse<String> exact = check(token, "Admin");
            HttpResponse<String> containing = check(token, "admin1");

            assertThat(body(exact)).isEqualTo(Map.of("normalizedUsername", "admin", "available", false));
            assertThat(body(containing).get("available")).isEqualTo(true);
        }
    }

    /**
     * DELETED 프로필은 스키마 CHECK가 username을 NULL로 강제해(plasurf-infra V8) 같은 이름의 DELETED 행을 만들 수 없다.
     * 그래서 DELETED를 빼는 조건은 테스트하지 않는다.
     */
    @Nested
    @DisplayName("이미 쓰이거나 재사용 제한 중인 이름")
    class Taken {

        @Test
        @DisplayName("활성 프로필이 쓰는 이름은 대문자로 보내도 available false다")
        void usedByActiveProfile() throws Exception {
            insertActiveProfile("surfer");

            HttpResponse<String> res = check(insertSession(NOW.plus(Duration.ofMinutes(25))), "SURFER");

            assertThat(body(res)).isEqualTo(Map.of("normalizedUsername", "surfer", "available", false));
        }

        @Test
        @DisplayName("재사용 제한이 아직 끝나지 않았으면 available false다")
        void reservedUntilFuture() throws Exception {
            insertReservation("surfer", NOW.plusSeconds(1));

            HttpResponse<String> res = check(insertSession(NOW.plus(Duration.ofMinutes(25))), "surfer");

            assertThat(body(res).get("available")).isEqualTo(false);
        }

        /** 경계: reserved_until이 지금과 같으면 제한이 끝났다(reserved_until > now일 때만 제한). */
        @Test
        @DisplayName("재사용 제한 시각이 지금이거나 지났으면 available true다")
        void reservedUntilPast() throws Exception {
            insertReservation("surfer", NOW);
            insertReservation("rider", NOW.minus(Duration.ofDays(1)));
            String token = insertSession(NOW.plus(Duration.ofMinutes(25)));

            HttpResponse<String> atNow = check(token, "surfer");
            HttpResponse<String> past = check(token, "rider");

            assertThat(body(atNow).get("available")).isEqualTo(true);
            assertThat(body(past).get("available")).isEqualTo(true);
        }
    }

    @Nested
    @DisplayName("요청 거절")
    class Rejected {

        @ParameterizedTest
        @ValueSource(strings = {"", "{}", "{\"username\":null}", "{\"username\":123}", "{\"username\":[\"a\"]}", "{\"username\":true}"})
        @DisplayName("본문이 없거나 username이 문자열이 아니면 400 VALIDATION_FAILED다")
        void invalidBody(String raw) throws Exception {
            HttpResponse<String> res = send(request(insertSession(NOW.plus(Duration.ofMinutes(25))), raw).build());

            assertThat(res.statusCode()).isEqualTo(400);
            assertThat(code(res)).isEqualTo("VALIDATION_FAILED");
        }

        @Test
        @DisplayName("가입 쿠키가 없으면 401 SIGNUP_SESSION_UNAVAILABLE이다")
        void withoutCookie() throws Exception {
            HttpResponse<String> res = send(request(null, "{\"username\":\"surfer\"}").build());

            assertThat(res.statusCode()).isEqualTo(401);
            assertThat(code(res)).isEqualTo("SIGNUP_SESSION_UNAVAILABLE");
        }

        @Test
        @DisplayName("가입 세션이 만료됐으면 401 SIGNUP_SESSION_UNAVAILABLE이다")
        void expiredSession() throws Exception {
            HttpResponse<String> res = check(insertSession(NOW), "surfer");

            assertThat(res.statusCode()).isEqualTo(401);
            assertThat(code(res)).isEqualTo("SIGNUP_SESSION_UNAVAILABLE");
        }

        @Test
        @DisplayName("Origin이 없거나 허용 출처가 아니면 403이다")
        void rejectsOrigin() throws Exception {
            String token = insertSession(NOW.plus(Duration.ofMinutes(25)));
            String raw = "{\"username\":\"surfer\"}";

            HttpResponse<String> missing = send(HttpRequest.newBuilder(uri())
                    .header("Content-Type", "application/json")
                    .header("Cookie", SignupSessionController.COOKIE_NAME + "=" + token)
                    .POST(HttpRequest.BodyPublishers.ofString(raw))
                    .build());
            HttpResponse<String> other = send(request(token, raw).setHeader("Origin", "http://evil.test").build());

            assertThat(missing.statusCode()).isEqualTo(403);
            assertThat(other.statusCode()).isEqualTo(403);
        }
    }

    private HttpResponse<String> check(String token, String username) throws Exception {
        return send(request(token, json.writeValueAsString(Map.of("username", username))).build());
    }

    private HttpRequest.Builder request(String token, String raw) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri())
                .header("Origin", ORIGIN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(raw));
        if (token != null) {
            builder.header("Cookie", SignupSessionController.COOKIE_NAME + "=" + token);
        }
        return builder;
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** 200 본문에 문서의 두 필드만 있는지 확인하고 값을 꺼낸다. */
    private Map<String, Object> body(HttpResponse<String> res) {
        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode node = json.readTree(res.body());
        assertThat(node.propertyNames()).containsExactlyInAnyOrder("normalizedUsername", "available");
        return Map.of("normalizedUsername", node.get("normalizedUsername").asString(),
                "available", node.get("available").asBoolean());
    }

    private String code(HttpResponse<String> res) {
        return json.readTree(res.body()).get("code").asString();
    }

    private URI uri() {
        return URI.create("http://localhost:" + port + CHECKS);
    }

    private String insertSession(Instant expiresAt) {
        RandomToken token = RandomToken.generate();
        jdbc.update("INSERT INTO signup_sessions (id, session_token_hash, created_at, expires_at) VALUES (uuidv7(), ?, ?, ?)",
                token.hash(), Timestamp.from(expiresAt.minus(Duration.ofMinutes(30))), Timestamp.from(expiresAt));
        return token.value();
    }

    private void insertActiveProfile(String username) {
        UUID accountId = jdbc.queryForObject("SELECT uuidv7()", UUID.class);
        Timestamp now = Timestamp.from(NOW);
        jdbc.update("INSERT INTO accounts (id, status, created_at, updated_at) VALUES (?, 'ACTIVE', ?, ?)", accountId, now, now);
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (uuidv7(), ?, 'ACTIVE', true, ?, 'PUBLIC', ?, ?)", accountId, username, now, now);
    }

    private void insertReservation(String username, Instant reservedUntil) {
        jdbc.update("INSERT INTO profile_username_reservations (username, reserved_until) VALUES (?, ?)",
                username, Timestamp.from(reservedUntil));
    }

    private void clear() {
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM profile_username_reservations");
        jdbc.update("DELETE FROM accounts");
        jdbc.update("DELETE FROM signup_sessions");
    }
}
