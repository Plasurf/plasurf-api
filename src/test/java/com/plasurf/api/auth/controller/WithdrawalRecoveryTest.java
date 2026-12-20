package com.plasurf.api.auth.controller;

import static com.plasurf.api.social.controller.SocialFixture.ts;
import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.auth.service.PasswordHasher;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.common.token.WithdrawalRecoveryTokens;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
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
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 탈퇴 복구 상태 조회와 탈퇴 철회를 실제 서버와 DB로 확인한다. 예약 상태는 직접 넣는다. 예약 API부터 이어지는 흐름은 WithdrawalTest가 본다.
 * 예약 때 인증 버전이 2로 올라간 계정이다. 토큰 자체의 검증은 WithdrawalRecoveryTokensTest, 쿠키 발급은 MemberLoginTest,
 * 비밀번호 재설정과 겹치는 경우는 PasswordResetTest가 본다.
 * 주의: 토큰과 오류 본문이 실패 출력에 나오지 않게 고정 설명을 쓴다.
 * 기준: plasurf-docs design/api/authentication.md "탈퇴 복구 상태 조회", "계정 탈퇴 철회", design/authentication.md "탈퇴 복구 인증",
 *       design/api/openapi/member/account-recovery.yaml getWithdrawalRecoveryStatus, recoverWithdrawnAccount
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("탈퇴 복구")
class WithdrawalRecoveryTest {

    private static final String ORIGIN = "http://web.test";
    private static final String PASSWORD = "correct horse battery";
    private static final Instant DEADLINE = NOW.plus(Duration.ofDays(20));
    private static final String RECOVERY = "plasurf_withdrawal_recovery";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    WithdrawalRecoveryTokens tokens;

    @Autowired
    PasswordHasher passwordHasher;

    @Autowired
    FixedTestClock.Adjustable clock;

    private final HttpClient http = HttpClient.newHttpClient();
    private SocialFixture f;
    private UUID account;
    private UUID profile;
    private String token;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        clear();
        account = f.account("ACTIVE");
        profile = f.profile(account, "PUBLIC");
        f.profile(account, "PUBLIC");
        setAccount("status = 'WITHDRAWAL_PENDING', auth_version = 2, withdrawal_requested_at = now(), purge_after = ?", DEADLINE);
        token = tokens.issue(account, 2, NOW, DEADLINE).value();
    }

    @AfterEach
    void clear() {
        jdbc.update("DELETE FROM login_throttles");
        jdbc.update("DELETE FROM password_credentials");
        f.clear();
        clock.reset();
    }

    @Test
    @DisplayName("조회는 200 { recoveryDeadline }이고 캐시 금지, 두 번 불러도 같고 아무것도 바꾸지 않는다")
    void showsDeadline() throws Exception {
        List<String> before = snapshot();

        HttpResponse<String> first = status(token);
        HttpResponse<String> second = status(token);

        assertThat(first.statusCode()).isEqualTo(200);
        f.assertNoStore(first);
        assertThat(f.body(first).propertyNames()).containsExactly("recoveryDeadline");
        assertThat(Instant.parse(f.body(first).get("recoveryDeadline").asString())).isEqualTo(DEADLINE);
        assertThat(first.headers().allValues("Set-Cookie").size()).isZero();
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("철회는 200 { accessToken, expiresAt, profileId(기본 프로필) }, 갱신 쿠키 발급, 복구 쿠키 제거. 계정은 ACTIVE가 되고 인증 버전은 그대로다")
    void recovers() throws Exception {
        clock.set(NOW.plusSeconds(60));

        HttpResponse<String> res = recover(token);

        assertThat(res.statusCode()).isEqualTo(200);
        f.assertNoStore(res);
        JsonNode body = f.body(res);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("accessToken", "expiresAt", "profileId");
        assertThat(body.get("profileId").asString()).isEqualTo(profile.toString());
        assertThat(Instant.parse(body.get("expiresAt").asString())).isEqualTo(NOW.plusSeconds(60).plus(Duration.ofMinutes(5)));
        assertThat(cookie(res, "plasurf_refresh")).containsExactlyInAnyOrder("Path=/api/v1", "Max-Age=604800", "Secure", "HttpOnly", "SameSite=Lax");
        assertThat(cookie(res, RECOVERY)).containsExactlyInAnyOrder(
                "Path=/api/v1/auth/withdrawal-recovery", "Max-Age=0", "Secure", "HttpOnly", "SameSite=Lax");
        assertThat(jdbc.queryForMap("SELECT status, withdrawal_requested_at, purge_after, auth_version, updated_at FROM accounts WHERE id = ?", account))
                .containsEntry("status", "ACTIVE").containsEntry("withdrawal_requested_at", null).containsEntry("purge_after", null)
                .containsEntry("auth_version", 2L).containsEntry("updated_at", ts(NOW.plusSeconds(60)));
        assertThat(openSessions()).isEqualTo(1);
        assertThat(me(body.get("accessToken").asString())).as("새 토큰").isEqualTo(200);
        assertThat(me(issuer.issue(account, UUID.randomUUID(), profile, 1, NOW, DEADLINE).value())).as("예약 전 토큰").isEqualTo(401);
    }

    @Test
    @DisplayName("로그인이 준 쿠키로 조회와 철회가 되고, 같은 쿠키를 다시 쓰면 둘 다 401이다. 토큰, 비밀번호, 이메일은 로그에 남지 않는다")
    void worksWithCookieFromLogin(CapturedOutput output) throws Exception {
        int logStart = output.getAll().length();
        jdbc.update("INSERT INTO password_credentials (account_id, password_hash, created_at, updated_at) VALUES (?, ?, ?, ?)",
                account, passwordHasher.hash(PASSWORD), ts(NOW), ts(NOW));

        HttpResponse<String> login = login();
        String issued = login.headers().firstValue("Set-Cookie").orElseThrow().split("[=;]")[1];

        assertThat(login.statusCode()).isEqualTo(409);
        assertThat(status(issued).statusCode()).isEqualTo(200);
        assertThat(recover(issued).statusCode()).isEqualTo(200);
        assertUnavailable(status(issued));
        assertUnavailable(recover(issued));
        assertThat(openSessions()).isEqualTo(1);
        assertThat(login().statusCode()).as("철회 뒤 로그인").isEqualTo(200);
        String logs = output.getAll().substring(logStart);
        assertThat(Stream.of(issued, PASSWORD, account + "@example.com").anyMatch(logs::contains)).as("로그에 비밀값").isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"쿠키 없음", "위조", "Access JWT", "토큰 만료", "인증 버전 다름", "없는 계정", "활성 계정", "파기 중", "탈퇴 완료", "마감 정각"})
    @DisplayName("쓸 수 없으면 조회와 철회 모두 401 WITHDRAWAL_RECOVERY_UNAVAILABLE이고 아무것도 바꾸지 않는다")
    void rejects(String reason) throws Exception {
        String spoiled = spoil(reason);
        List<String> before = snapshot();

        assertUnavailable(status(spoiled));
        assertUnavailable(recover(spoiled));
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("철회는 Origin이 없거나 허용한 출처가 아니면 403이고 아무것도 바꾸지 않는다")
    void verifiesOrigin() throws Exception {
        List<String> before = snapshot();

        f.assertError(send("POST", "/auth/withdrawal-recovery", token, null, ""), 403, "FORBIDDEN");
        f.assertError(send("POST", "/auth/withdrawal-recovery", token, "http://evil.test", ""), 403, "FORBIDDEN");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Nested
    @DisplayName("동시에 실행하면")
    class Concurrent {

        private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

        @AfterEach
        void close() {
            pool.close();
        }

        @Test
        @DisplayName("같은 쿠키로 두 번 철회하면 계정 잠금에서 기다렸다가 하나만 200, 나머지는 401이고 세션은 하나다")
        void sameCookieTwice() throws Exception {
            Future<HttpResponse<String>> first;
            Future<HttpResponse<String>> second;
            try (HeldLock lock = HeldLock.on(lockAccount())) {
                first = pool.submit(() -> recover(token));
                second = pool.submit(() -> recover(token));
                lock.awaitWaiters(2);
            }

            assertThat(List.of(first.get().statusCode(), second.get().statusCode())).containsExactlyInAnyOrder(200, 401);
            assertThat(openSessions()).isEqualTo(1);
        }

        /** 토큰 만료와 복구 마감을 따로 지나게 한다. 보통은 토큰 만료가 마감을 넘지 않아 한쪽 확인이 빠져도 드러나지 않는다. */
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"복구 마감", "토큰 만료"})
        @DisplayName("계정 잠금을 기다리는 사이 기한이 지나면 401이고 아무것도 바꾸지 않는다")
        void expiresWhileWaiting(String what) throws Exception {
            Instant deadline = NOW.plusSeconds(300);
            if (what.equals("복구 마감")) {
                setAccount("purge_after = ?", deadline);
            }
            List<String> before = snapshot();
            Future<HttpResponse<String>> recovery;
            try (HeldLock lock = HeldLock.on(lockAccount())) {
                recovery = pool.submit(() -> recover(token));
                lock.awaitWaiters(1);
                clock.set(what.equals("복구 마감") ? deadline : NOW.plus(Duration.ofMinutes(10)));
            }

            assertUnavailable(recovery.get());
            assertThat(snapshot()).isEqualTo(before);
        }

        /** 갱신 토큰 INSERT는 계정 전환과 세션 INSERT 뒤다. 그 쿼리를 취소해 앞의 두 변경도 함께 취소되는지 본다. */
        @Test
        @DisplayName("세션 발급이 실패하면 500이고 계정은 예약 상태로 남아 같은 쿠키로 다시 철회할 수 있다")
        void rollsBackWhenSessionFails() throws Exception {
            List<String> before = snapshot();
            Future<HttpResponse<String>> res;
            try (HeldLock lock = HeldLock.on("LOCK TABLE member_refresh_tokens IN SHARE MODE")) {
                res = pool.submit(() -> recover(token));
                lock.awaitWaiters(1);
                assertThat(jdbc.queryForList("SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE query ILIKE 'insert into member_refresh_tokens%' "
                        + "AND wait_event_type = 'Lock'", Boolean.class)).as("취소한 쿼리").containsExactly(true);
                assertThat(res.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(500);
            }

            assertThat(snapshot()).isEqualTo(before);
            assertThat(recover(token).statusCode()).isEqualTo(200);
        }

        @Test
        @DisplayName("상태 조회가 계정을 읽는 사이 토큰이 만료되면 401이다")
        void expiresWhileReading() throws Exception {
            Future<HttpResponse<String>> res;
            try (HeldLock lock = HeldLock.on("LOCK TABLE accounts IN ACCESS EXCLUSIVE MODE")) {
                res = pool.submit(() -> status(token));
                lock.awaitWaiters(1);
                clock.set(NOW.plus(Duration.ofMinutes(10)));
            }

            assertUnavailable(res.get());
        }

        @Test
        @DisplayName("파기 작업이 먼저 계정을 잠그고 PURGING으로 바꾸면 기다렸다가 401이다")
        void purgeFirst() throws Exception {
            Future<HttpResponse<String>> recovery;
            try (HeldLock lock = HeldLock.on(lockAccount())) {
                recovery = pool.submit(() -> recover(token));
                lock.awaitWaiters(1);
                lock.execute("UPDATE accounts SET status = 'PURGING' WHERE id = '" + account + "'");
                lock.commit();
            }

            assertUnavailable(recovery.get());
            assertThat(openSessions()).isZero();
        }

        private String lockAccount() {
            return "SELECT id FROM accounts WHERE id = '" + account + "' FOR NO KEY UPDATE";
        }
    }

    // ---- 데이터 준비

    /** 복구할 수 없게 바꾸고 보낼 쿠키 값을 돌려준다. */
    private String spoil(String reason) {
        switch (reason) {
            case "쿠키 없음" -> {
                return null;
            }
            case "위조" -> {
                return token.substring(0, token.lastIndexOf('.') + 1) + "A".repeat(43);
            }
            case "Access JWT" -> {
                return issuer.issue(account, UUID.randomUUID(), profile, 2, NOW, DEADLINE).value();
            }
            case "토큰 만료" -> clock.set(NOW.plus(Duration.ofMinutes(10)));
            case "인증 버전 다름" -> setAccount("auth_version = 3");
            case "없는 계정" -> {
                return tokens.issue(UUID.randomUUID(), 2, NOW, DEADLINE).value();
            }
            case "활성 계정" -> setAccount("status = 'ACTIVE', withdrawal_requested_at = NULL, purge_after = NULL");
            case "파기 중" -> setAccount("status = 'PURGING'");
            case "탈퇴 완료" -> setAccount("status = 'WITHDRAWN', withdrawn_at = now(), email = NULL, email_verified_at = NULL");
            case "마감 정각" -> setAccount("purge_after = ?", NOW);
            default -> throw new IllegalArgumentException(reason);
        }
        return token;
    }

    private void setAccount(String columns, Instant... values) {
        Object[] args = Stream.concat(Arrays.stream(values).map(SocialFixture::ts), Stream.of(account)).toArray();
        jdbc.update("UPDATE accounts SET " + columns + " WHERE id = ?", args);
    }

    // ---- 요청과 확인

    private HttpResponse<String> status(String cookie) throws Exception {
        return send("GET", "/auth/withdrawal-recovery", cookie, null, "");
    }

    private HttpResponse<String> recover(String cookie) throws Exception {
        return send("POST", "/auth/withdrawal-recovery", cookie, ORIGIN, "");
    }

    private HttpResponse<String> login() throws Exception {
        return send("POST", "/auth/session", null, ORIGIN, "{\"email\":\"" + account + "@example.com\",\"password\":\"" + PASSWORD + "\"}");
    }

    private HttpResponse<String> send(String method, String path, String cookie, String origin, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
                .header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        if (cookie != null) {
            builder.header("Cookie", RECOVERY + "=" + cookie);
        }
        if (origin != null) {
            builder.header("Origin", origin);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private int me(String accessToken) throws Exception {
        return f.send("GET", "/me/account", "Bearer " + accessToken, null).statusCode();
    }

    private void assertUnavailable(HttpResponse<String> res) {
        f.assertError(res, 401, "WITHDRAWAL_RECOVERY_UNAVAILABLE");
        assertThat(res.headers().allValues("Set-Cookie").size()).as("실패 응답에 Set-Cookie 없음").isZero();
    }

    /** 이름이 같은 Set-Cookie의 속성. 값과 Expires(시스템 시각으로 계산)는 뺀다. */
    private static List<String> cookie(HttpResponse<String> res, String name) {
        List<String> found = res.headers().allValues("Set-Cookie").stream().filter(value -> value.startsWith(name + "=")).toList();
        assertThat(found.size()).as(name + " 쿠키 수").isEqualTo(1);
        return Arrays.stream(found.getFirst().split("; ")).skip(1).filter(part -> !part.startsWith("Expires=")).toList();
    }

    private int openSessions() {
        return jdbc.queryForObject("SELECT count(*) FROM member_sessions s JOIN member_refresh_tokens t ON t.session_id = s.id "
                + "WHERE s.account_id = ? AND s.revoked_at IS NULL AND t.status = 'ACTIVE'", Integer.class, account);
    }

    private List<String> snapshot() {
        return Stream.of("accounts", "profiles", "member_sessions", "member_refresh_tokens")
                .flatMap(table -> jdbc.queryForList("SELECT t::text FROM " + table + " t ORDER BY 1", String.class).stream()).toList();
    }
}
