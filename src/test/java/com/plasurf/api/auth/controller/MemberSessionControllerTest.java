package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 액세스 토큰 갱신. 세션과 토큰의 시각 판단 세부는 MemberSessionTest, MemberRefreshTokenTest가 본다.
 * 여기서는 HTTP 응답(상태, 코드, 헤더, 쿠키)과 DB 상태, 같은 쿠키의 동시 요청을 확인한다.
 * 주의: 갱신 토큰과 Access JWT 원문이 실패 출력에 나오지 않게, 쿠키와 본문은 값 대신 속성과 고정 설명으로 확인한다.
 * 기준: plasurf-docs design/api/authentication.md "액세스 토큰 갱신", "세션 사용 규칙"(소비된 토큰은 401, 세션 유지: PR #5),
 *       design/authentication.md "회원 세션과 갱신", design/api/openapi/member/authentication.yaml refreshSession, AccessSession,
 *       infrastructure/deployment.md "쿠키와 요청 출처 검증"
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "plasurf.allowed-origins=" + MemberSessionControllerTest.ORIGIN)
@Import({PostgresTestDatabase.class, MemberSessionControllerTest.TestBeans.class})
@DisplayName("액세스 토큰 갱신 API")
class MemberSessionControllerTest {

    static final String ORIGIN = "http://web.test";
    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String REFRESH = "/api/v1/auth/session/refresh";
    private static final String COOKIE = "plasurf_refresh";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    MovableClock clock;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {
        @Bean
        @Primary
        MovableClock movableClock() {
            return new MovableClock();
        }
    }

    /**
     * 평소에는 NOW에 멈춰 있다. 잠금을 기다리는 동안 시각이 흐르는 경우를 만들려고 테스트가 옮길 수 있게 한다.
     * readsInOrder: 읽을 때마다 다음 값을 내주고, 다 쓰면 마지막 값에 멈춘다. 서비스와 컨트롤러가 읽는 시각을 다르게 할 때 쓴다.
     */
    static class MovableClock extends Clock {

        private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
        private final ConcurrentLinkedQueue<Instant> queued = new ConcurrentLinkedQueue<>();

        void set(Instant instant) {
            queued.clear();
            now.set(instant);
        }

        void readsInOrder(Instant... instants) {
            queued.clear();
            queued.addAll(List.of(instants));
        }

        @Override
        public Instant instant() {
            Instant next = queued.poll();
            if (next != null) {
                now.set(next);
            }
            return now.get();
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
        }
    }

    @BeforeEach
    void setUp() {
        clock.set(NOW);
        clear();
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("200 { accessToken, expiresAt, profileId }, 캐시 금지, 가입 완료와 같은 속성의 새 갱신 쿠키")
    void refreshesWithDefaultProfile() throws Exception {
        Login login = login();

        HttpResponse<String> res = refresh(cookie(login.token().value()), "{}");

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
        JsonNode body = json.readTree(res.body());
        assertThat(body.propertyNames()).as("응답 필드").containsExactlyInAnyOrder("accessToken", "expiresAt", "profileId");
        assertThat(body.get("profileId").asString()).as("기본 프로필").isEqualTo(login.profile().toString());
        assertThat(Instant.parse(body.get("expiresAt").asString())).as("Access JWT 만료 = 지금 + 5분").isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        assertThat(cookieAttributes(res)).as("쿠키 속성")
                .containsExactlyInAnyOrder("Path=/api/v1", "Max-Age=604800", "Secure", "HttpOnly", "SameSite=Lax");
        assertThat(newCookieValue(res).equals(login.token().value())).as("새 토큰은 이전과 다르다").isFalse();
        assertThat(meStatus(body.get("accessToken").asString())).as("새 Access JWT로 내 계정 조회").isEqualTo(200);
    }

    @Test
    @DisplayName("한 트랜잭션: 기존 토큰 USED와 후속 연결, 새 토큰 ACTIVE(세션 만료), 세션 last_seen_at과 유휴 만료 연장")
    void rotatesTokenAndExtendsSession() throws Exception {
        Login login = login();

        HttpResponse<String> res = refresh(cookie(login.token().value()), "{}");

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        byte[] newHash = RandomToken.hashOf(newCookieValue(res));
        Map<String, Object> old = jdbc.queryForMap("SELECT status, consumed_at, replaced_by_id FROM member_refresh_tokens WHERE token_hash = ?",
                (Object) login.token().hash());
        Map<String, Object> next = jdbc.queryForMap("SELECT id, status, expires_at, issued_at FROM member_refresh_tokens WHERE token_hash = ?",
                (Object) newHash);
        assertThat(old.get("status")).as("기존 토큰 상태").isEqualTo("USED");
        assertThat(((Timestamp) old.get("consumed_at")).toInstant()).as("소비 시각").isEqualTo(NOW);
        assertThat(old.get("replaced_by_id")).as("후속 토큰").isEqualTo(next.get("id"));
        assertThat(next.get("status")).as("새 토큰 상태").isEqualTo("ACTIVE");
        assertThat(((Timestamp) next.get("issued_at")).toInstant()).isEqualTo(NOW);
        assertThat(((Timestamp) next.get("expires_at")).toInstant()).as("새 토큰 만료 = 연장한 세션 만료").isEqualTo(NOW.plus(Duration.ofDays(7)));
        Map<String, Object> session = jdbc.queryForMap("SELECT last_seen_at, idle_expires_at, revoked_at FROM member_sessions WHERE id = ?", login.session());
        assertThat(((Timestamp) session.get("last_seen_at")).toInstant()).isEqualTo(NOW);
        assertThat(((Timestamp) session.get("idle_expires_at")).toInstant()).as("유휴 만료 = 지금 + 7일").isEqualTo(NOW.plus(Duration.ofDays(7)));
        assertThat(session.get("revoked_at")).isNull();
    }

    @Test
    @DisplayName("최대 만료가 가까우면 유휴 만료, 새 토큰, 쿠키 Max-Age, Access JWT 만료가 모두 최대 만료에서 멈춘다")
    void clampsToAbsoluteExpiry() throws Exception {
        Instant absolute = NOW.plus(Duration.ofMinutes(2));
        Login login = login(absolute.minus(Duration.ofDays(30)), absolute, absolute);

        HttpResponse<String> res = refresh(cookie(login.token().value()), "{}");

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        assertThat(Instant.parse(json.readTree(res.body()).get("expiresAt").asString())).as("Access JWT 만료").isEqualTo(absolute);
        assertThat(cookieAttributes(res)).as("쿠키 Max-Age").contains("Max-Age=120");
        assertThat(jdbc.queryForObject("SELECT idle_expires_at FROM member_sessions WHERE id = ?", Timestamp.class, login.session()).toInstant())
                .as("유휴 만료").isEqualTo(absolute);
        assertThat(jdbc.queryForObject("SELECT expires_at FROM member_refresh_tokens WHERE status = 'ACTIVE'", Timestamp.class).toInstant())
                .as("새 토큰 만료").isEqualTo(absolute);
    }

    /**
     * 쿠키 Max-Age는 응답을 만들 때의 시각으로 다시 계산하고, 그사이 만료가 지났으면 0이다(PR #34 2차 리뷰).
     * 서비스가 NOW(만료 2분 전)에 회전하고, 컨트롤러가 응답을 만들 때는 만료 뒤인 경우를 시계로 만든다.
     */
    @Test
    @DisplayName("응답을 만들 때 갱신 쿠키의 남은 수명이 없으면 Max-Age=0이다")
    void maxAgeIsZeroWhenExpiredBeforeResponse() throws Exception {
        Instant absolute = NOW.plus(Duration.ofMinutes(2));
        Login login = login(absolute.minus(Duration.ofDays(30)), absolute, absolute);
        clock.readsInOrder(NOW, absolute.plusSeconds(60));

        HttpResponse<String> res = refresh(cookie(login.token().value()), "{}");

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        assertThat(cookieAttributes(res)).as("쿠키 Max-Age").contains("Max-Age=0");
    }

    @Test
    @DisplayName("교체된 쿠키로 다시 갱신할 수 있고, 소비된 쿠키는 401 SESSION_UNAVAILABLE이지만 세션과 새 토큰은 유지한다")
    void reusedTokenIsRejectedWithoutRevokingSession() throws Exception {
        Login login = login();
        HttpResponse<String> first = refresh(cookie(login.token().value()), "{}");
        String second = newCookieValue(first);

        HttpResponse<String> reused = refresh(cookie(login.token().value()), "{}");

        assertError(reused, 401, "SESSION_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT revoked_at FROM member_sessions WHERE id = ?", Timestamp.class, login.session())).as("세션 폐기 안 함").isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM member_refresh_tokens WHERE token_hash = ?", String.class, (Object) RandomToken.hashOf(second)))
                .as("교체된 토큰 유지").isEqualTo("ACTIVE");
        assertThat(refresh(cookie(second), "{}").statusCode()).as("교체된 쿠키로 갱신").isEqualTo(200);
    }

    @Test
    @DisplayName("profileId를 주면 그 프로필로 발급한다. 대문자 16진수 UUID도 받는다")
    void refreshesWithChosenProfile() throws Exception {
        Login login = login();
        UUID second = insertProfile(login.account(), false, "ACTIVE");

        HttpResponse<String> res = refresh(cookie(login.token().value()), profileBody(second.toString().toUpperCase()));

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        assertThat(json.readTree(res.body()).get("profileId").asString()).isEqualTo(second.toString());
    }

    @Test
    @DisplayName("없는 프로필, 다른 계정 프로필은 404 NOT_FOUND, 내 삭제 프로필은 409 PROFILE_UNAVAILABLE. 토큰을 소비하지 않고 쿠키도 바꾸지 않는다")
    void rejectsUnavailableProfileWithoutConsuming() throws Exception {
        Login login = login();
        UUID otherAccount = insertAccount("ACTIVE");
        UUID others = insertProfile(otherAccount, true, "ACTIVE");
        UUID deleted = insertProfile(login.account(), false, "DELETED");
        String cookie = cookie(login.token().value());

        assertError(refresh(cookie, profileBody(UUID.randomUUID().toString())), 404, "NOT_FOUND");
        assertError(refresh(cookie, profileBody(others.toString())), 404, "NOT_FOUND");
        assertError(refresh(cookie, profileBody(deleted.toString())), 409, "PROFILE_UNAVAILABLE");

        assertThat(tokenStatus(login.token())).as("기존 토큰 유지").isEqualTo("ACTIVE");
        assertThat(refresh(cookie, "{}").statusCode()).as("같은 쿠키로 기본 프로필 갱신").isEqualTo(200);
    }

    @Test
    @DisplayName("본문이 없거나 profileId가 문자열 UUID가 아니면 400 VALIDATION_FAILED. 토큰을 소비하지 않는다")
    void rejectsMalformedBody() throws Exception {
        Login login = login();
        String cookie = cookie(login.token().value());
        String hex = login.profile().toString().replace("-", "");

        assertError(refresh(cookie, null), 400, "VALIDATION_FAILED");
        assertError(refresh(cookie, "{\"profileId\": 123}"), 400, "VALIDATION_FAILED");
        assertError(refresh(cookie, profileBody(hex)), 400, "VALIDATION_FAILED");
        assertError(refresh(cookie, profileBody("{" + login.profile() + "}")), 400, "VALIDATION_FAILED");
        assertError(refresh(cookie, profileBody("not-a-uuid")), 400, "VALIDATION_FAILED");

        assertThat(tokenStatus(login.token())).as("기존 토큰 유지").isEqualTo("ACTIVE");
    }

    /**
     * 근거: openapi/member/authentication.yaml refreshSession (profileId는 type: string, nullable 아님. 생략만 허용)
     * 확인: 고치기 전 {"profileId": null}이 기본 프로필로 200이었다(2026-12-11, PR #34 2차 리뷰).
     */
    @Test
    @DisplayName("profileId에 null을 명시하면 400 VALIDATION_FAILED이고 토큰을 소비하지 않는다. 생략은 기본 프로필이다")
    void rejectsExplicitNullProfileId() throws Exception {
        Login login = login();
        String cookie = cookie(login.token().value());

        assertError(refresh(cookie, "{\"profileId\": null}"), 400, "VALIDATION_FAILED");

        assertThat(tokenStatus(login.token())).as("기존 토큰 유지").isEqualTo("ACTIVE");
        HttpResponse<String> omitted = refresh(cookie, "{}");
        assertThat(omitted.statusCode()).as("생략하면 200").isEqualTo(200);
        assertThat(json.readTree(omitted.body()).get("profileId").asString()).as("기본 프로필").isEqualTo(login.profile().toString());
    }

    @Test
    @DisplayName("쿠키가 없거나, 비었거나, 형식이 다르거나, 긴 값이거나, 어느 토큰과도 맞지 않으면 401 SESSION_UNAVAILABLE")
    void rejectsMissingOrUnknownCookie() throws Exception {
        login();

        assertError(refresh(null, "{}"), 401, "SESSION_UNAVAILABLE");
        assertError(refresh(COOKIE + "=", "{}"), 401, "SESSION_UNAVAILABLE");
        assertError(refresh(cookie("not a token"), "{}"), 401, "SESSION_UNAVAILABLE");
        assertError(refresh(cookie("a".repeat(4096)), "{}"), 401, "SESSION_UNAVAILABLE");
        assertError(refresh(cookie(RandomToken.generate().value()), "{}"), 401, "SESSION_UNAVAILABLE");
    }

    /**
     * 같은 이름 쿠키가 둘이면 Spring @CookieValue는 먼저 온 값을 쓴다(WebUtils.getCookie). 문서에 정한 동작이 없어 그 동작을 그대로 둔다.
     * 먼저 온 값이 맞지 않으면 뒤의 유효한 값으로 넘어가지 않는다.
     */
    @Test
    @DisplayName("같은 이름 쿠키가 둘이면 먼저 온 값만 본다")
    void usesFirstOfDuplicateCookies() throws Exception {
        Login login = login();
        String valid = cookie(login.token().value());
        String unknown = cookie(RandomToken.generate().value());

        assertError(refresh(unknown + "; " + valid, "{}"), 401, "SESSION_UNAVAILABLE");
        assertThat(tokenStatus(login.token())).as("뒤의 유효한 토큰 유지").isEqualTo("ACTIVE");
        assertThat(refresh(valid + "; " + unknown, "{}").statusCode()).as("앞이 유효하면 갱신").isEqualTo(200);
    }

    @Test
    @DisplayName("토큰이 USED, REVOKED이거나 만료됐으면 401 SESSION_UNAVAILABLE. 만료 시각 정각도 만료다")
    void rejectsUnusableToken() throws Exception {
        Login used = login();
        jdbc.update("UPDATE member_refresh_tokens SET status = 'USED', consumed_at = ? WHERE session_id = ?", ts(NOW), used.session());
        Login revoked = login();
        jdbc.update("UPDATE member_refresh_tokens SET status = 'REVOKED', revoked_at = ? WHERE session_id = ?", ts(NOW), revoked.session());
        Login expired = login();
        jdbc.update("UPDATE member_refresh_tokens SET expires_at = ? WHERE session_id = ?", ts(NOW), expired.session());

        assertError(refresh(cookie(used.token().value()), "{}"), 401, "SESSION_UNAVAILABLE");
        assertError(refresh(cookie(revoked.token().value()), "{}"), 401, "SESSION_UNAVAILABLE");
        assertError(refresh(cookie(expired.token().value()), "{}"), 401, "SESSION_UNAVAILABLE");
    }

    @Test
    @DisplayName("세션이 폐기됐으면 401 SESSION_UNAVAILABLE")
    void rejectsRevokedSession() throws Exception {
        Login revoked = login();
        jdbc.update("UPDATE member_sessions SET revoked_at = ?, revoke_reason = 'LOGOUT' WHERE id = ?", ts(NOW.minusSeconds(1)), revoked.session());

        assertError(refresh(cookie(revoked.token().value()), "{}"), 401, "SESSION_UNAVAILABLE");
    }

    /**
     * 갱신 토큰은 만료 전으로 두고 세션만 만료시켜 세션 검사 때문에 401인지 본다.
     * 확인: 서비스에서 session.isUsableAt 검사를 지우면 이 테스트와 최대 만료 테스트가 200으로 실패한다(2026-12-11, PR #34 리뷰).
     */
    @Test
    @DisplayName("갱신 토큰이 유효해도 세션의 유휴 만료 정각이 되면 401 SESSION_UNAVAILABLE이고 토큰을 소비하지 않는다")
    void rejectsIdleExpiredSession() throws Exception {
        Login idle = login(NOW.minus(Duration.ofDays(8)), NOW, NOW.plus(Duration.ofDays(22)));
        keepTokenUntil(idle, NOW.plus(Duration.ofDays(1)));

        assertError(refresh(cookie(idle.token().value()), "{}"), 401, "SESSION_UNAVAILABLE");
        assertThat(tokenStatus(idle.token())).as("실패하면 토큰을 소비하지 않는다").isEqualTo("ACTIVE");
    }

    /** 갱신 토큰은 만료 전으로 두고 세션만 만료시킨다(rejectsIdleExpiredSession과 같은 이유). */
    @Test
    @DisplayName("갱신 토큰이 유효해도 세션의 최대 만료 정각이 되면 401 SESSION_UNAVAILABLE이고 토큰을 소비하지 않는다")
    void rejectsAbsoluteExpiredSession() throws Exception {
        Login absolute = login(NOW.minus(Duration.ofDays(30)), NOW.plus(Duration.ofDays(1)), NOW);
        keepTokenUntil(absolute, NOW.plus(Duration.ofDays(1)));

        assertError(refresh(cookie(absolute.token().value()), "{}"), 401, "SESSION_UNAVAILABLE");
        assertThat(tokenStatus(absolute.token())).as("실패하면 토큰을 소비하지 않는다").isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("계정이 ACTIVE가 아니면 401 SESSION_UNAVAILABLE")
    void rejectsInactiveAccount() throws Exception {
        Login login = login();
        jdbc.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = ?, purge_after = ? WHERE id = ?",
                ts(NOW), ts(NOW.plus(Duration.ofDays(30))), login.account());

        assertError(refresh(cookie(login.token().value()), "{}"), 401, "SESSION_UNAVAILABLE");
    }

    @Test
    @DisplayName("세션이나 계정 오류(401)가 프로필 오류(404, 409)보다 먼저다")
    void sessionErrorsComeBeforeProfileErrors() throws Exception {
        Login expired = login(NOW.minus(Duration.ofDays(8)), NOW, NOW.plus(Duration.ofDays(22)));
        UUID others = insertProfile(insertAccount("ACTIVE"), true, "ACTIVE");
        Login used = login();
        jdbc.update("UPDATE member_refresh_tokens SET status = 'USED', consumed_at = ? WHERE session_id = ?", ts(NOW), used.session());
        Login inactive = login();
        UUID deleted = insertProfile(inactive.account(), false, "DELETED");
        jdbc.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = ?, purge_after = ? WHERE id = ?",
                ts(NOW), ts(NOW.plus(Duration.ofDays(30))), inactive.account());

        assertError(refresh(cookie(expired.token().value()), profileBody(others.toString())), 401, "SESSION_UNAVAILABLE");
        assertError(refresh(cookie(used.token().value()), profileBody(UUID.randomUUID().toString())), 401, "SESSION_UNAVAILABLE");
        assertError(refresh(cookie(inactive.token().value()), profileBody(deleted.toString())), 401, "SESSION_UNAVAILABLE");
    }

    @Test
    @DisplayName("Origin이 없거나 허용 출처가 아니면 403 FORBIDDEN이고 토큰을 소비하지 않는다")
    void rejectsMissingOrForeignOrigin() throws Exception {
        Login login = login();
        String cookie = cookie(login.token().value());

        assertError(send(null, cookie, "{}"), 403, "FORBIDDEN");
        assertError(send("http://evil.test", cookie, "{}"), 403, "FORBIDDEN");

        assertThat(tokenStatus(login.token())).as("기존 토큰 유지").isEqualTo("ACTIVE");
    }

    /**
     * 가설: 잠금이 없으면 두 요청이 같은 ACTIVE 토큰을 함께 읽고 둘 다 후속 토큰을 넣으려다 uq_refresh_active_session에 걸려 500이 난다.
     * 세션 행을 먼저 잠그면 뒤 요청은 앞 요청이 커밋한 뒤 USED를 읽고 401로 끝난다. 경합을 여러 번 만들려고 다섯 번 반복한다.
     * 확인: 두 저장소의 @Lock을 지우고 실행 → 0회차 Expecting actual: [500, 200] to contain exactly in any order: [200, 401] (2026-12-10)
     */
    @Test
    @DisplayName("같은 쿠키로 두 요청을 동시에 보내면 하나만 200, 다른 하나는 401이고 세션의 ACTIVE 토큰은 1개다")
    void concurrentRefreshesRotateOnce() throws Exception {
        for (int round = 0; round < 5; round++) {
            Login login = login();
            String cookie = cookie(login.token().value());

            CompletableFuture<HttpResponse<String>> a = http.sendAsync(request(ORIGIN, cookie, "{}"), HttpResponse.BodyHandlers.ofString());
            CompletableFuture<HttpResponse<String>> b = http.sendAsync(request(ORIGIN, cookie, "{}"), HttpResponse.BodyHandlers.ofString());
            List<Integer> statuses = List.of(a.join().statusCode(), b.join().statusCode());

            assertThat(statuses).as("상태 코드 (" + round + "회차)").containsExactlyInAnyOrder(200, 401);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM member_refresh_tokens WHERE session_id = ? AND status = 'ACTIVE'",
                    Integer.class, login.session())).as("ACTIVE 토큰 수").isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM member_refresh_tokens WHERE session_id = ?", Integer.class, login.session()))
                    .as("발급한 토큰 수").isEqualTo(2);
        }
    }

    /**
     * 근거: design/api/authentication.md "세션 사용 규칙" (두 만료 시각 중 먼저 오는 시점부터 해당 세션으로 토큰을 발급할 수 없다)
     * 앞 요청이 세션 행을 잠근 동안 세션과 토큰이 만료되면, 기다리던 요청은 잠금을 얻은 뒤의 시각으로 판단해 401이어야 한다.
     * 테스트가 세션 행을 잠근 채 요청을 보내고, 요청이 잠금을 기다리는 것을 본 뒤 시계를 만료 뒤로 옮기고 잠금을 푼다.
     */
    @Test
    @DisplayName("세션 잠금을 기다리는 동안 만료되면 401 SESSION_UNAVAILABLE이고 토큰을 소비하지 않는다")
    void judgesExpiryWithTimeAfterLock() throws Exception {
        Instant expiry = NOW.plus(Duration.ofMinutes(1));
        Login login = login(NOW.minus(Duration.ofDays(1)), expiry, NOW.plus(Duration.ofDays(29)));

        HttpResponse<String> res;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement("SELECT 1 FROM member_sessions WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, login.session());
                lock.execute();
            }
            int holderPid;
            try (PreparedStatement pid = holder.prepareStatement("SELECT pg_backend_pid()"); var rs = pid.executeQuery()) {
                rs.next();
                holderPid = rs.getInt(1);
            }
            CompletableFuture<HttpResponse<String>> pending =
                    http.sendAsync(request(ORIGIN, cookie(login.token().value()), "{}"), HttpResponse.BodyHandlers.ofString());
            awaitBlockedBy(holderPid);
            clock.set(expiry.plusSeconds(1));
            holder.commit();
            res = pending.join();
        }

        assertError(res, 401, "SESSION_UNAVAILABLE");
        assertThat(tokenStatus(login.token())).as("기존 토큰 유지").isEqualTo("ACTIVE");
    }

    /**
     * 갱신 요청 연결이 테스트가 잡은 잠금(holderPid)에 실제로 막힐 때까지 기다린다. 5초 안에 없으면 실패한다.
     * pg_blocking_pids로 보는 이유: wait_event_type = 'Lock'만 보면 다른 테스트나 다른 잠금을 기다리는 연결도 세어 시계를 너무 일찍 옮길 수 있다.
     */
    private void awaitBlockedBy(int holderPid) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            Integer waiting = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))",
                    Integer.class, holderPid);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("갱신 요청이 세션 잠금을 기다리지 않았다");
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

    private HttpResponse<String> refresh(String cookie, String body) throws Exception {
        return send(ORIGIN, cookie, body);
    }

    private HttpResponse<String> send(String origin, String cookie, String body) throws Exception {
        return http.send(request(origin, cookie, body), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String origin, String cookie, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + REFRESH))
                .header("Content-Type", "application/json")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (origin != null) {
            builder.header("Origin", origin);
        }
        if (cookie != null) {
            builder.header("Cookie", cookie);
        }
        return builder.build();
    }

    private int meStatus(String accessToken) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me/account"))
                .header("Authorization", "Bearer " + accessToken).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static String cookie(String value) {
        return COOKIE + "=" + value;
    }

    private static String profileBody(String profileId) {
        return "{\"profileId\": \"" + profileId + "\"}";
    }

    /**
     * Set-Cookie 하나에서 이름=값을 뺀 속성. 값(토큰 원문)이 실패 출력에 나오지 않게 한다.
     * Expires는 뺀다: ResponseCookie가 고정 Clock이 아니라 시스템 시각으로 계산한다. 만료는 Max-Age로 본다.
     */
    private static List<String> cookieAttributes(HttpResponse<String> res) {
        List<String> cookies = res.headers().allValues("Set-Cookie");
        assertThat(cookies.size()).as("Set-Cookie 수").isEqualTo(1);
        assertThat(cookies.getFirst().startsWith(COOKIE + "=")).as("갱신 쿠키 이름").isTrue();
        String[] parts = cookies.getFirst().split("; ");
        return Arrays.stream(parts).skip(1).filter(part -> !part.startsWith("Expires=")).toList();
    }

    private static String newCookieValue(HttpResponse<String> res) {
        cookieAttributes(res);
        String first = res.headers().allValues("Set-Cookie").getFirst().split("; ")[0];
        return first.substring((COOKIE + "=").length());
    }

    private String tokenStatus(RandomToken token) {
        return jdbc.queryForObject("SELECT status FROM member_refresh_tokens WHERE token_hash = ?", String.class, (Object) token.hash());
    }

    /** 실패 응답에는 Set-Cookie가 없다. 본문은 code만 본다(토큰이 실패 출력에 나오지 않게). */
    private void assertError(HttpResponse<String> res, int status, String code) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        assertThat(json.readTree(res.body()).get("code").asString()).as("오류 코드").isEqualTo(code);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
        assertThat(res.headers().allValues("Set-Cookie").size()).as("실패 응답에 Set-Cookie 없음").isZero();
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
