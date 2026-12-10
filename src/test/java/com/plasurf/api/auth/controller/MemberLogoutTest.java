package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 로그아웃. 세션과 토큰의 폐기 판단 세부는 MemberSessionTest, MemberRefreshTokenTest가 본다.
 * 여기서는 인증 수단의 순서(쿠키 먼저, 없으면 Access JWT), HTTP 응답(상태, 코드, 헤더, 쿠키 제거)과 DB 상태를 확인한다.
 * 주의: 갱신 토큰과 Access JWT 원문이 실패 출력에 나오지 않게, 쿠키와 본문은 값 대신 속성과 고정 설명으로 확인한다.
 * 기준: plasurf-docs design/api/authentication.md "로그아웃" (처리 조건은 plasurf-docs PR #7, fc9ca35),
 *       design/authentication.md "회원 세션과 갱신" (일반 로그아웃 행), design/data-model.md member_sessions.revoke_reason,
 *       design/api/openapi/member/authentication.yaml signOut, infrastructure/deployment.md "쿠키와 요청 출처 검증"
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "plasurf.allowed-origins=" + MemberLogoutTest.ORIGIN)
@Import({PostgresTestDatabase.class, MemberLogoutTest.TestBeans.class})
@DisplayName("로그아웃 API")
class MemberLogoutTest {

    static final String ORIGIN = "http://web.test";
    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String SESSION = "/api/v1/auth/session";
    private static final String COOKIE = "plasurf_refresh";
    /** 지우는 쿠키의 속성. 발급(갱신 테스트의 속성)과 이름, 경로, 속성이 같고 Max-Age만 0이다. */
    private static final List<String> CLEARED = List.of("Path=/api/v1", "Max-Age=0", "Secure", "HttpOnly", "SameSite=Lax");

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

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
    void setUp() {
        clear();
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("쿠키로 204, 캐시 금지, 쿠키 제거. 세션은 revoked_at과 LOGOUT, 토큰은 REVOKED와 revoked_at")
    void logsOutWithCookie() throws Exception {
        Login login = login();

        HttpResponse<String> res = logout(ORIGIN, cookie(login.token().value()), null);

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(204);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
        assertThat(res.body()).as("본문 없음").isEmpty();
        assertCookieCleared(res);
        assertRevokedByLogout(login);
    }

    /** 회원 웹은 다른 출처라 DELETE 전에 preflight를 보낸다. 기준: infrastructure/deployment.md "회원 API의 CORS와 쿠키" */
    @Test
    @DisplayName("허용 출처의 DELETE preflight에는 DELETE와 자격 증명을 허용한다")
    void preflightAllowsDelete() throws Exception {
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + SESSION))
                .header("Origin", ORIGIN)
                .header("Access-Control-Request-Method", "DELETE")
                .header("Access-Control-Request-Headers", "authorization")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Access-Control-Allow-Origin")).hasValue(ORIGIN);
        assertThat(res.headers().firstValue("Access-Control-Allow-Credentials")).hasValue("true");
        assertThat(res.headers().firstValue("Access-Control-Allow-Methods")).hasValueSatisfying(v ->
                assertThat(v.split(",\\s*")).contains("DELETE"));
        assertThat(res.headers().firstValue("Access-Control-Allow-Headers")).hasValueSatisfying(v ->
                assertThat(v.toLowerCase()).contains("authorization"));
    }

    @Test
    @DisplayName("Origin이 없거나 허용 출처가 아니면 403 FORBIDDEN이고 쿠키도 세션도 그대로다")
    void rejectsMissingOrForeignOrigin() throws Exception {
        Login login = login();
        String cookie = cookie(login.token().value());

        HttpResponse<String> missing = logout(null, cookie, null);
        HttpResponse<String> foreign = logout("http://evil.test", cookie, null);

        assertError(missing, 403, "FORBIDDEN");
        assertError(foreign, 403, "FORBIDDEN");
        assertThat(missing.headers().allValues("Set-Cookie")).as("쿠키를 지우지 않는다").isEmpty();
        assertThat(foreign.headers().allValues("Set-Cookie")).as("쿠키를 지우지 않는다").isEmpty();
        assertUntouched(login);
    }

    /** 401에도 쿠키 제거를 넣는다(문서). 세션을 폐기하지 않는다(소비된 토큰은 여러 탭 경합에서 정상, plasurf-docs PR #5). */
    @Test
    @DisplayName("소비되거나 폐기된 토큰, 만료된 토큰은 401 SESSION_UNAVAILABLE과 쿠키 제거. 세션과 토큰은 그대로다")
    void rejectsUnusableTokenAndClearsCookie() throws Exception {
        Login used = login();
        jdbc.update("UPDATE member_refresh_tokens SET status = 'USED', consumed_at = ? WHERE session_id = ?", ts(NOW), used.session());
        Login revoked = login();
        jdbc.update("UPDATE member_refresh_tokens SET status = 'REVOKED', revoked_at = ? WHERE session_id = ?", ts(NOW), revoked.session());
        Login expired = login();
        jdbc.update("UPDATE member_refresh_tokens SET expires_at = ? WHERE session_id = ?", ts(NOW), expired.session());

        for (Login login : List.of(used, revoked, expired)) {
            HttpResponse<String> res = logout(ORIGIN, cookie(login.token().value()), null);

            assertError(res, 401, "SESSION_UNAVAILABLE");
            assertCookieCleared(res);
            assertThat(sessionRevokedAt(login)).as("세션 폐기 안 함").isNull();
        }
        assertThat(tokenStatus(used.token())).isEqualTo("USED");
        assertThat(tokenStatus(expired.token())).as("만료된 토큰을 폐기하지 않는다").isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("세션이 이미 폐기됐거나 유휴, 최대 만료가 지났으면 401 SESSION_UNAVAILABLE과 쿠키 제거. 폐기 시각과 사유는 그대로다")
    void rejectsEndedSessionAndClearsCookie() throws Exception {
        Instant earlier = NOW.minusSeconds(60);
        Login revoked = login();
        jdbc.update("UPDATE member_sessions SET revoked_at = ?, revoke_reason = 'OTHER' WHERE id = ?", ts(earlier), revoked.session());
        Login idle = login(NOW.minus(Duration.ofDays(8)), NOW, NOW.plus(Duration.ofDays(22)));
        keepTokenUntil(idle, NOW.plus(Duration.ofDays(1)));
        Login absolute = login(NOW.minus(Duration.ofDays(30)), NOW.plus(Duration.ofDays(1)), NOW);
        keepTokenUntil(absolute, NOW.plus(Duration.ofDays(1)));

        for (Login login : List.of(revoked, idle, absolute)) {
            HttpResponse<String> res = logout(ORIGIN, cookie(login.token().value()), null);

            assertError(res, 401, "SESSION_UNAVAILABLE");
            assertCookieCleared(res);
            assertThat(tokenStatus(login.token())).as("토큰 그대로").isEqualTo("ACTIVE");
        }
        Map<String, Object> session = jdbc.queryForMap("SELECT revoked_at, revoke_reason FROM member_sessions WHERE id = ?", revoked.session());
        assertThat(((Timestamp) session.get("revoked_at")).toInstant()).isEqualTo(earlier);
        assertThat(session.get("revoke_reason")).isEqualTo("OTHER");
        assertThat(sessionRevokedAt(idle)).isNull();
        assertThat(sessionRevokedAt(absolute)).isNull();
    }

    @Test
    @DisplayName("쿠키가 비었거나 어느 토큰과도 맞지 않으면 401 SESSION_UNAVAILABLE과 쿠키 제거")
    void rejectsEmptyOrUnknownCookie() throws Exception {
        Login login = login();

        HttpResponse<String> empty = logout(ORIGIN, COOKIE + "=", null);
        HttpResponse<String> unknown = logout(ORIGIN, cookie(RandomToken.generate().value()), null);

        assertError(empty, 401, "SESSION_UNAVAILABLE");
        assertCookieCleared(empty);
        assertError(unknown, 401, "SESSION_UNAVAILABLE");
        assertCookieCleared(unknown);
        assertUntouched(login);
    }

    @Test
    @DisplayName("쿠키 없이 Access JWT로 204와 쿠키 제거. sid 세션과 그 ACTIVE 토큰을 폐기한다")
    void logsOutWithAccessToken() throws Exception {
        Login login = login();

        HttpResponse<String> res = logout(null, null, bearer(login));

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(204);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertCookieCleared(res);
        assertRevokedByLogout(login);
    }

    /** 로그아웃 뒤에도 그 JWT는 만료 전까지 유효하므로 같은 JWT로 다시 와도 204다(문서). */
    @Test
    @DisplayName("Access JWT의 세션이 이미 폐기되거나 만료됐으면 바꾸지 않고 204. 같은 JWT로 두 번 로그아웃해도 204")
    void endedSessionWithAccessTokenIsNoContent() throws Exception {
        Instant earlier = NOW.minusSeconds(60);
        Login revoked = login();
        jdbc.update("UPDATE member_sessions SET revoked_at = ?, revoke_reason = 'OTHER' WHERE id = ?", ts(earlier), revoked.session());
        Login idle = login(NOW.minus(Duration.ofDays(8)), NOW, NOW.plus(Duration.ofDays(22)));
        keepTokenUntil(idle, NOW.plus(Duration.ofDays(1)));
        Login twice = login();

        assertThat(logout(null, null, bearer(revoked)).statusCode()).as("폐기된 세션").isEqualTo(204);
        assertThat(logout(null, null, bearer(idle)).statusCode()).as("만료된 세션").isEqualTo(204);
        assertThat(logout(null, null, bearer(twice)).statusCode()).as("첫 로그아웃").isEqualTo(204);
        HttpResponse<String> again = logout(null, null, bearer(twice));

        assertThat(again.statusCode()).as("두 번째 로그아웃").isEqualTo(204);
        assertCookieCleared(again);
        Map<String, Object> session = jdbc.queryForMap("SELECT revoked_at, revoke_reason FROM member_sessions WHERE id = ?", revoked.session());
        assertThat(((Timestamp) session.get("revoked_at")).toInstant()).as("폐기 시각 그대로").isEqualTo(earlier);
        assertThat(session.get("revoke_reason")).as("폐기 사유 그대로").isEqualTo("OTHER");
        assertThat(tokenStatus(revoked.token())).isEqualTo("ACTIVE");
        assertThat(sessionRevokedAt(idle)).as("만료된 세션은 폐기하지 않는다").isNull();
        assertThat(tokenStatus(idle.token())).isEqualTo("ACTIVE");
        assertRevokedByLogout(twice);
    }

    @Test
    @DisplayName("쿠키도 Authorization도 없으면 401 AUTHENTICATION_REQUIRED. Origin만 있어도 같다")
    void rejectsWithoutCredentials() throws Exception {
        assertError(logout(null, null, null), 401, "AUTHENTICATION_REQUIRED");
        assertError(logout(ORIGIN, null, null), 401, "AUTHENTICATION_REQUIRED");
    }

    /** JWT 경로의 검증은 MemberPrincipalResolver 규칙 그대로다(GET /me/account와 같다). 세부는 MyAccountControllerTest가 본다. */
    @Test
    @DisplayName("쿠키 없이 잘못된 JWT는 401, 계정이 쓸 수 없으면 401 SESSION_UNAVAILABLE, 삭제된 프로필은 409. 세션은 그대로다")
    void accessTokenFollowsMemberRules() throws Exception {
        Login login = login();
        Login withdrawing = login();
        jdbc.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = ?, purge_after = ? WHERE id = ?",
                ts(NOW), ts(NOW.plus(Duration.ofDays(30))), withdrawing.account());
        UUID deleted = insertProfile(login.account(), false, "DELETED");

        assertError(logout(null, null, "Bearer not.a.jwt"), 401, "AUTHENTICATION_REQUIRED");
        assertError(logout(null, null, bearer(withdrawing)), 401, "SESSION_UNAVAILABLE");
        assertError(logout(null, null, bearer(login.account(), login.session(), deleted)), 409, "PROFILE_UNAVAILABLE");

        assertUntouched(login);
        assertUntouched(withdrawing);
    }

    @Test
    @DisplayName("쿠키와 JWT가 함께 오면 쿠키 쪽 세션만 폐기한다")
    void cookieWinsOverAccessToken() throws Exception {
        Login byCookie = login();
        Login byJwt = login();

        HttpResponse<String> res = logout(ORIGIN, cookie(byCookie.token().value()), bearer(byJwt));

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(204);
        assertRevokedByLogout(byCookie);
        assertUntouched(byJwt);
    }

    @Test
    @DisplayName("쿠키가 쓸 수 없으면 유효한 JWT가 함께 와도 401 SESSION_UNAVAILABLE이고 JWT 쪽 세션은 그대로다")
    void unusableCookieDoesNotFallBackToAccessToken() throws Exception {
        Login used = login();
        jdbc.update("UPDATE member_refresh_tokens SET status = 'USED', consumed_at = ? WHERE session_id = ?", ts(NOW), used.session());
        Login byJwt = login();

        HttpResponse<String> res = logout(ORIGIN, cookie(used.token().value()), bearer(byJwt));

        assertError(res, 401, "SESSION_UNAVAILABLE");
        assertUntouched(byJwt);
    }

    @Test
    @DisplayName("로그아웃한 쿠키로 갱신하면 401 SESSION_UNAVAILABLE")
    void refreshAfterLogoutIsRejected() throws Exception {
        Login login = login();
        String cookie = cookie(login.token().value());
        assertThat(logout(ORIGIN, cookie, null).statusCode()).as("로그아웃").isEqualTo(204);

        HttpResponse<String> refresh = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + SESSION + "/refresh"))
                .header("Content-Type", "application/json")
                .header("Origin", ORIGIN)
                .header("Cookie", cookie)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build(), HttpResponse.BodyHandlers.ofString());

        assertError(refresh, 401, "SESSION_UNAVAILABLE");
    }

    /**
     * 가설: 로그아웃이 갱신과 다른 순서(토큰 → 세션)로 잠그면 같은 쿠키의 갱신과 서로 기다리다 교착되어 한쪽이 500이 된다.
     * 같은 순서(세션 → 토큰)면 한쪽이 끝난 뒤 다른 쪽이 바뀐 상태를 읽는다. 갱신이 먼저면 로그아웃은 USED 토큰이라 401,
     * 로그아웃이 먼저면 갱신은 REVOKED 토큰이라 401이다. 경합을 여러 번 만들려고 다섯 번 반복한다.
     * 확인: 로그아웃을 토큰 → 세션 순서로 잠그고 두 잠금 사이에 50ms를 두면 0회차 Expecting actual: [500, 204],
     *       로그에 deadlock detected (2026-12-11)
     */
    @Test
    @DisplayName("같은 쿠키로 갱신과 로그아웃을 동시에 보내면 하나만 성공하고 다른 하나는 401이다")
    void concurrentRefreshAndLogoutSucceedOnce() throws Exception {
        for (int round = 0; round < 5; round++) {
            Login login = login();
            String cookie = cookie(login.token().value());

            CompletableFuture<HttpResponse<String>> refresh = http.sendAsync(HttpRequest.newBuilder(
                            URI.create("http://localhost:" + port + SESSION + "/refresh"))
                    .header("Content-Type", "application/json").header("Origin", ORIGIN).header("Cookie", cookie)
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            CompletableFuture<HttpResponse<String>> logout = http.sendAsync(request(ORIGIN, cookie, null), HttpResponse.BodyHandlers.ofString());
            int refreshStatus = refresh.join().statusCode();
            int logoutStatus = logout.join().statusCode();

            assertThat(List.of(refreshStatus, logoutStatus)).as("상태 코드 [갱신, 로그아웃] (" + round + "회차)")
                    .isIn(List.of(200, 401), List.of(401, 204));
            Integer active = jdbc.queryForObject("SELECT count(*) FROM member_refresh_tokens WHERE session_id = ? AND status = 'ACTIVE'",
                    Integer.class, login.session());
            if (logoutStatus == 204) {
                assertThat(sessionRevokedAt(login)).as("로그아웃이 먼저면 세션 폐기").isNotNull();
                assertThat(active).as("ACTIVE 토큰 수").isZero();
            } else {
                assertThat(sessionRevokedAt(login)).as("갱신이 먼저면 세션 유지").isNull();
                assertThat(active).as("ACTIVE 토큰 수").isEqualTo(1);
            }
        }
    }

    private record Login(UUID account, UUID profile, UUID session, RandomToken token) {
    }

    /** 하루 전에 로그인한 세션: 유휴 만료 6일 뒤, 최대 만료 29일 뒤. */
    private Login login() {
        return login(NOW.minus(Duration.ofDays(1)), NOW.plus(Duration.ofDays(6)), NOW.plus(Duration.ofDays(29)));
    }

    private Login login(Instant createdAt, Instant idleExpiresAt, Instant absoluteExpiresAt) {
        UUID account = insertAccount("ACTIVE");
        UUID profile = insertProfile(account, true, "ACTIVE");
        UUID session = UUID.randomUUID();
        jdbc.update("INSERT INTO member_sessions (id, account_id, created_at, last_seen_at, idle_expires_at, absolute_expires_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", session, account, ts(createdAt), ts(createdAt), ts(idleExpiresAt), ts(absoluteExpiresAt));
        RandomToken token = RandomToken.generate();
        Instant expiresAt = idleExpiresAt.isBefore(absoluteExpiresAt) ? idleExpiresAt : absoluteExpiresAt;
        jdbc.update("INSERT INTO member_refresh_tokens (id, session_id, token_hash, status, issued_at, expires_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                UUID.randomUUID(), session, token.hash(), ts(createdAt), ts(expiresAt));
        return new Login(account, profile, session, token);
    }

    /** 세션 만료와 상관없이 갱신 토큰 만료만 바꾼다. 세션 검사만 따로 확인할 때 쓴다. */
    private void keepTokenUntil(Login login, Instant expiresAt) {
        jdbc.update("UPDATE member_refresh_tokens SET expires_at = ? WHERE session_id = ?", ts(expiresAt), login.session());
    }

    /** JWT 만료가 세션 만료에 묶이지 않게 세션 만료를 하루 뒤로 넘긴다. 세션이 끝난 경우도 유효한 JWT로 보내려는 것이다. */
    private String bearer(Login login) {
        return bearer(login.account(), login.session(), login.profile());
    }

    private String bearer(UUID account, UUID session, UUID profile) {
        return "Bearer " + issuer.issue(account, session, profile, 1, NOW, NOW.plus(Duration.ofDays(1))).value();
    }

    private HttpResponse<String> logout(String origin, String cookie, String authorization) throws Exception {
        return http.send(request(origin, cookie, authorization), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String origin, String cookie, String authorization) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + SESSION)).DELETE();
        if (origin != null) {
            builder.header("Origin", origin);
        }
        if (cookie != null) {
            builder.header("Cookie", cookie);
        }
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return builder.build();
    }

    private static String cookie(String value) {
        return COOKIE + "=" + value;
    }

    /**
     * Set-Cookie 하나가 갱신 쿠키를 지우는지 본다: 같은 이름에 빈 값, 발급과 같은 경로와 속성, Max-Age=0.
     * Expires는 뺀다: ResponseCookie가 고정 Clock이 아니라 시스템 시각으로 계산한다.
     */
    private static void assertCookieCleared(HttpResponse<String> res) {
        List<String> cookies = res.headers().allValues("Set-Cookie");
        assertThat(cookies.size()).as("Set-Cookie 수").isEqualTo(1);
        String[] parts = cookies.getFirst().split("; ");
        assertThat(parts[0]).as("갱신 쿠키 이름과 빈 값").isEqualTo(COOKIE + "=");
        assertThat(Arrays.stream(parts).skip(1).filter(part -> !part.startsWith("Expires=")).toList()).as("쿠키 속성")
                .containsExactlyInAnyOrderElementsOf(CLEARED);
    }

    private void assertRevokedByLogout(Login login) {
        Map<String, Object> session = jdbc.queryForMap("SELECT revoked_at, revoke_reason FROM member_sessions WHERE id = ?", login.session());
        assertThat(((Timestamp) session.get("revoked_at")).toInstant()).as("세션 폐기 시각").isEqualTo(NOW);
        assertThat(session.get("revoke_reason")).as("폐기 사유").isEqualTo("LOGOUT");
        Map<String, Object> token = jdbc.queryForMap("SELECT status, revoked_at, consumed_at, replaced_by_id FROM member_refresh_tokens WHERE token_hash = ?",
                (Object) login.token().hash());
        assertThat(token.get("status")).as("토큰 상태").isEqualTo("REVOKED");
        assertThat(((Timestamp) token.get("revoked_at")).toInstant()).as("토큰 폐기 시각").isEqualTo(NOW);
        assertThat(token.get("consumed_at")).as("소비가 아니다").isNull();
        assertThat(token.get("replaced_by_id")).as("후속 토큰 없음").isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member_refresh_tokens WHERE session_id = ?", Integer.class, login.session()))
                .as("새 토큰을 만들지 않는다").isEqualTo(1);
    }

    private void assertUntouched(Login login) {
        assertThat(sessionRevokedAt(login)).as("세션 폐기 안 함").isNull();
        assertThat(tokenStatus(login.token())).as("토큰 그대로").isEqualTo("ACTIVE");
    }

    private Timestamp sessionRevokedAt(Login login) {
        return jdbc.queryForObject("SELECT revoked_at FROM member_sessions WHERE id = ?", Timestamp.class, login.session());
    }

    private String tokenStatus(RandomToken token) {
        return jdbc.queryForObject("SELECT status FROM member_refresh_tokens WHERE token_hash = ?", String.class, (Object) token.hash());
    }

    /** 본문은 code만 본다(토큰이 실패 출력에 나오지 않게). Set-Cookie는 테스트마다 따로 본다. */
    private void assertError(HttpResponse<String> res, int status, String code) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        assertThat(json.readTree(res.body()).get("code").asString()).as("오류 코드").isEqualTo(code);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
    }

    private UUID insertAccount(String status) {
        UUID id = UUID.randomUUID();
        boolean active = status.equals("ACTIVE");
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, withdrawal_requested_at, purge_after, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                id, id + "@example.com", ts(NOW), status, active ? null : ts(NOW), active ? null : ts(NOW.plus(Duration.ofDays(30))), ts(NOW), ts(NOW));
        return id;
    }

    private UUID insertProfile(UUID account, boolean isDefault, String status) {
        UUID id = UUID.randomUUID();
        boolean active = status.equals("ACTIVE");
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, deleted_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, account, status, isDefault, active ? "u" + id.toString().substring(0, 8) : null, active ? "PUBLIC" : null,
                active ? null : ts(NOW), ts(NOW), ts(NOW));
        return id;
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        jdbc.update("DELETE FROM member_refresh_tokens");
        jdbc.update("DELETE FROM member_sessions");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM accounts");
    }
}
