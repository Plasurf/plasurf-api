package com.plasurf.api.auth.controller;

import static com.plasurf.api.social.controller.SocialFixture.ts;
import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.auth.entity.LinkToken;
import com.plasurf.api.auth.entity.VerificationCode;
import com.plasurf.api.auth.service.EmailCodeDigester;
import com.plasurf.api.auth.service.MemberSessionService;
import com.plasurf.api.auth.service.PasswordHasher;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.infra.mail.InMemoryEmailCodeSender;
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
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 계정 탈퇴 예약을 실제 서버와 DB로 확인한다. 코드 발송은 WithdrawalChallengeTest, 철회의 세부 경우는 WithdrawalRecoveryTest가 본다.
 * 주의: 토큰과 코드가 실패 출력에 나오지 않게 고정 설명을 쓴다.
 * 기준: plasurf-docs design/api/openapi/member/account-recovery.yaml scheduleWithdrawal, design/api/authentication.md "계정 탈퇴 예약",
 *       design/data-lifecycle.md "계정 탈퇴와 복구", design/api/README.md "이메일 코드 오류", design/data-model.md accounts, member_sessions
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("계정 탈퇴 예약")
class WithdrawalTest {

    private static final String CODE = "135790";
    private static final String WRONG = "024681";
    private static final String PASSWORD = "correct horse battery";
    private static final String PATH = "/me/account/withdrawal";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    EmailCodeDigester digester;

    @Autowired
    PasswordHasher passwordHasher;

    @Autowired
    MemberSessionService memberSessionService;

    @Autowired
    InMemoryEmailCodeSender sender;

    @Autowired
    FixedTestClock.Adjustable clock;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private final HttpClient http = HttpClient.newHttpClient();
    private SocialFixture f;
    private UUID account;
    private UUID profile;
    /** 갱신 토큰이 있는 열린 세션 둘. 탈퇴는 session으로 요청한다. */
    private UUID session;
    private UUID otherSession;
    private String refresh;
    private UUID challenge;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        clear();
        account = f.account("ACTIVE");
        profile = f.profile(account, "PUBLIC");
        jdbc.update("INSERT INTO password_credentials (account_id, password_hash, created_at, updated_at) VALUES (?, ?, ?, ?)",
                account, passwordHasher.hash(PASSWORD), ts(NOW), ts(NOW));
        session = session(account);
        refresh = refreshToken(session);
        otherSession = session(account);
        refreshToken(otherSession);
        challenge = UUID.randomUUID();
        verification(challenge, "WITHDRAWAL_REQUEST", session, digester.digest(new VerificationCode(CODE)));
    }

    @AfterEach
    void clear() {
        owner.execute("ALTER TABLE member_refresh_tokens DROP CONSTRAINT IF EXISTS test_failure");
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM login_throttles");
        jdbc.update("DELETE FROM password_credentials");
        f.clear();
        sender.clear();
        clock.reset();
    }

    /** 시계를 나노초까지 옮긴다. 저장은 마이크로초까지라 응답이 저장 전의 값을 쓰면 어긋난다. */
    @Test
    @DisplayName("200 { recoveryDeadline }과 갱신 쿠키 제거. 계정은 30일 뒤 마감의 예약 상태가 되고 모든 세션과 토큰이 WITHDRAWAL로 폐기된다")
    void schedules() throws Exception {
        UUID second = f.profile(account, "PRIVATE");
        UUID loggedOut = session(account);
        jdbc.update("UPDATE member_sessions SET revoked_at = ?, revoke_reason = 'LOGOUT' WHERE id = ?", ts(NOW), loggedOut);
        UUID stranger = f.account("ACTIVE");
        refreshToken(session(stranger));
        List<String> profiles = rows("profiles", "true");
        List<String> untouched = rows("member_sessions", "account_id <> ? OR id = ?", account, loggedOut);
        clock.set(NOW.plusSeconds(60).plusNanos(123_456_789));
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);

        HttpResponse<String> res = schedule(CODE);

        assertThat(res.statusCode()).isEqualTo(200);
        f.assertNoStore(res);
        assertThat(f.body(res).propertyNames()).containsExactly("recoveryDeadline");
        assertThat(Instant.parse(f.body(res).get("recoveryDeadline").asString())).isEqualTo(now.plus(Duration.ofDays(30)));
        List<String> cookies = res.headers().allValues("Set-Cookie");
        assertThat(cookies).hasSize(1);
        assertThat(Arrays.stream(cookies.getFirst().split("; ")).filter(part -> !part.startsWith("Expires=")))
                .containsExactlyInAnyOrder("plasurf_refresh=", "Path=/api/v1", "Max-Age=0", "Secure", "HttpOnly", "SameSite=Lax");
        assertThat(jdbc.queryForMap("SELECT * FROM accounts WHERE id = ?", account)).containsEntry("status", "WITHDRAWAL_PENDING")
                .containsEntry("withdrawal_requested_at", ts(now)).containsEntry("purge_after", ts(now.plus(Duration.ofDays(30))))
                .containsEntry("auth_version", 2L).containsEntry("updated_at", ts(now)).containsEntry("email", account + "@example.com");
        assertThat(jdbc.queryForList("SELECT revoked_at, revoke_reason FROM member_sessions WHERE id IN (?, ?)", session, otherSession))
                .containsOnly(Map.of("revoked_at", ts(now), "revoke_reason", "WITHDRAWAL")).hasSize(2);
        assertThat(jdbc.queryForList("SELECT status, revoked_at FROM member_refresh_tokens WHERE session_id IN (?, ?)", session, otherSession))
                .containsOnly(Map.of("status", "REVOKED", "revoked_at", ts(now))).hasSize(2);
        assertThat(jdbc.queryForMap("SELECT * FROM email_verifications")).containsEntry("verified_at", ts(now))
                .containsEntry("consumed_at", ts(now)).containsEntry("failed_attempts", 0);
        assertThat(rows("profiles", "true")).as("프로필 상태와 사용자명").isEqualTo(profiles).hasSize(2).anyMatch(row -> row.contains(second.toString()));
        assertThat(rows("member_sessions", "account_id <> ? OR id = ?", account, loggedOut)).isEqualTo(untouched);
        assertThat(jdbc.queryForMap("SELECT status, auth_version FROM accounts WHERE id = ?", stranger))
                .containsEntry("status", "ACTIVE").containsEntry("auth_version", 1L);
    }

    /** 뒤 순서의 잘못을 함께 넣어 앞 오류가 나오는지 본다. */
    @Nested
    @DisplayName("토큰 인증 → 본문 형식 → 현재 세션 → 코드 순서로 확인하고, 거절하면 아무것도 바뀌지 않는다")
    class Rejected {

        @Test
        @DisplayName("토큰이 없으면 401, 토큰 프로필이 지워졌으면 409로 본문이 틀려도 먼저 거절한다")
        void authenticationFirst() throws Exception {
            unchanged(() -> f.send("POST", PATH, null, "{}"), 401, "AUTHENTICATION_REQUIRED");
            f.deleteProfile(profile);
            unchanged(() -> f.send("POST", PATH, bearer(session), "{}"), 409, "PROFILE_UNAVAILABLE");
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "{}", "{\"challengeId\":\"CH\"}", "{\"code\":\"135790\"}", "{\"challengeId\":\"CH\",\"code\":\"13579\"}",
                "{\"challengeId\":\"CH\",\"code\":135790}", "{\"challengeId\":\"1\",\"code\":\"135790\"}"})
        @DisplayName("본문 형식이 틀리면 로그아웃한 세션이어도 400 VALIDATION_FAILED")
        void invalidBody(String body) throws Exception {
            memberSessionService.logoutSession(session);

            unchanged(() -> f.send("POST", PATH, bearer(session), body.replace("CH", challenge.toString())), 400, "VALIDATION_FAILED");
        }

        @Test
        @DisplayName("로그아웃, 만료, 다른 계정의 세션이면 코드가 틀려도 401이고 틀린 횟수를 세지 않는다")
        void unusableSession() throws Exception {
            UUID expired = session(account);
            jdbc.update("UPDATE member_sessions SET idle_expires_at = ? WHERE id = ?", ts(NOW), expired);
            memberSessionService.logoutSession(session);

            for (UUID unusable : List.of(session, expired, session(f.account("ACTIVE")))) {
                unchanged(() -> schedule(unusable, CODE), 401, "SESSION_UNAVAILABLE");
                unchanged(() -> schedule(unusable, WRONG), 401, "SESSION_UNAVAILABLE");
            }
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource(delimiter = '|', value = {"만료 정각 | expires_at = timestamptz '2026-12-11T03:00:00Z'", "소비 | consumed_at = now()",
                "폐기 | invalidated_at = now()", "활성화 전 | issued_at = NULL", "없는 코드 | id = gen_random_uuid()",
                "다른 계정 | target_id = gen_random_uuid()",
                "같은 계정의 다른 세션 | session_id = (SELECT id FROM member_sessions WHERE id <> email_verifications.session_id)",
                "다른 용도 | purpose = 'PROFILE_DELETE', target_type = 'PROFILE'", "발급 뒤 등록 이메일 변경 | email = 'before@example.com'"})
        @DisplayName("쓸 수 없는 코드는 맞아도 틀려도 409 EMAIL_CHALLENGE_UNAVAILABLE")
        void unusableChallenge(String reason, String change) throws Exception {
            jdbc.update("UPDATE email_verifications SET " + change);

            unchanged(() -> schedule(CODE), 409, "EMAIL_CHALLENGE_UNAVAILABLE");
            unchanged(() -> schedule(WRONG), 409, "EMAIL_CHALLENGE_UNAVAILABLE");
        }

        private void unchanged(Callable<HttpResponse<String>> request, int status, String code) throws Exception {
            List<String> before = snapshot();

            HttpResponse<String> res = request.call();

            f.assertError(res, status, code);
            assertThat(res.headers().allValues("Set-Cookie").size()).as("실패 응답에 Set-Cookie 없음").isZero();
            assertThat(snapshot()).isEqualTo(before);
        }
    }

    @Test
    @DisplayName("틀린 코드는 400이고 횟수만 남는다. 10번째는 409이고 그 뒤에는 맞는 코드도 409다")
    void countsWrongCodes() throws Exception {
        for (int i = 1; i <= 9; i++) {
            f.assertError(schedule(WRONG), 400, "EMAIL_CODE_INVALID");
            assertThat(failedAttempts()).isEqualTo(i);
        }

        f.assertError(schedule(WRONG), 409, "EMAIL_CHALLENGE_UNAVAILABLE");

        assertThat(failedAttempts()).isEqualTo(10);
        f.assertError(schedule(CODE), 409, "EMAIL_CHALLENGE_UNAVAILABLE");
        assertThat(accountStatus()).isEqualTo("ACTIVE");
        assertThat(activeTokens()).isEqualTo(2);
    }

    /** 마지막에 하는 갱신 토큰 폐기를 제약으로 실패시킨다. 그 앞의 코드 소비, 계정 전환, 세션 폐기가 모두 되돌아가야 한다. */
    @Test
    @DisplayName("폐기 도중 실패하면 500이고 코드 소비까지 되돌려, 같은 코드로 다시 예약할 수 있다")
    void rollsBackEverything() throws Exception {
        List<String> before = snapshot();
        owner.execute("ALTER TABLE member_refresh_tokens ADD CONSTRAINT test_failure CHECK (status <> 'REVOKED') NOT VALID");

        assertThat(schedule(CODE).statusCode()).isEqualTo(500);

        assertThat(snapshot()).isEqualTo(before);
        owner.execute("ALTER TABLE member_refresh_tokens DROP CONSTRAINT test_failure");
        assertThat(schedule(CODE).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("코드 발송 → 예약 → 로그인 409 → 철회로 이어지고, 예약 동안 다른 회원에게 보이지 않으며, 예약 전 토큰은 철회 뒤에도 401이다")
    void wholeFlow(CapturedOutput output) throws Exception {
        int logStart = output.getAll().length();
        String viewer = f.bearer(f.member());
        String before = "Bearer " + f.body(login()).get("accessToken").asString();
        assertThat(visibleTo(viewer)).as("예약 전").isEqualTo(200);

        HttpResponse<String> sent = f.send("POST", PATH + "/email-challenges", before, null);
        assertThat(sent.statusCode()).isEqualTo(201);
        InMemoryEmailCodeSender.SentCode mail = sender.sent().getLast();
        assertThat(mail.email().equals(account + "@example.com")).as("등록 이메일로 발송").isTrue();
        HttpResponse<String> scheduled = f.send("POST", PATH, before, body(UUID.fromString(f.body(sent).get("challengeId").asString()), mail.code()));
        assertThat(scheduled.statusCode()).isEqualTo(200);
        assertThat(visibleTo(viewer)).as("예약 중").isEqualTo(404);
        assertThat(me(before)).as("예약 뒤 이전 토큰").isEqualTo(401);

        HttpResponse<String> pending = login();
        f.assertError(pending, 409, "WITHDRAWAL_PENDING");
        String recovery = pending.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
        HttpResponse<String> status = send("GET", "/auth/withdrawal-recovery", recovery, "");
        assertThat(status.body().equals(scheduled.body())).as("조회한 마감이 예약 응답과 같다").isTrue();
        HttpResponse<String> recovered = send("POST", "/auth/withdrawal-recovery", recovery, "");

        assertThat(recovered.statusCode()).isEqualTo(200);
        assertThat(me("Bearer " + f.body(recovered).get("accessToken").asString())).as("새 세션").isEqualTo(200);
        assertThat(me(before)).as("철회 뒤 이전 토큰").isEqualTo(401);
        assertThat(visibleTo(viewer)).as("철회 뒤").isEqualTo(200);
        String logs = output.getAll().substring(logStart);
        assertThat(logs.contains(account + "@example.com")).as("로그에 이메일").isFalse();
        assertThat(logs.matches("(?s).*(?<![0-9])" + mail.code() + "(?![0-9]).*")).as("로그에 코드").isFalse();
    }

    /** 다른 트랜잭션이 잠금을 쥔 자리에 요청을 세웠다가 푼다. */
    @Nested
    @DisplayName("동시에 실행하면")
    class Concurrent {

        private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

        @AfterEach
        void close() {
            pool.shutdownNow();
        }

        @Test
        @DisplayName("같은 코드로 두 번 내면 계정 잠금에서 기다렸다가 하나만 200, 나머지는 401")
        void sameCodeTwice() throws Exception {
            Future<HttpResponse<String>> first;
            Future<HttpResponse<String>> second;
            try (HeldLock lock = HeldLock.on(lockAccount())) {
                first = pool.submit(() -> schedule(CODE));
                second = pool.submit(() -> schedule(CODE));
                lock.awaitWaiters(2);
            }

            assertThat(List.of(status(first), status(second))).containsExactlyInAnyOrder(200, 401);
            assertThat(authVersion()).isEqualTo(2);
        }

        /** 로그인을 세션 INSERT 앞에 세운다. 계정을 약하게 잠그면 예약이 로그인을 기다리지 않고 열린 세션을 먼저 읽어 새 세션을 놓친다. */
        @Test
        @DisplayName("로그인이 먼저면 예약은 기다렸다가 그 로그인이 만든 세션까지 폐기한다")
        void loginFirst() throws Exception {
            Future<HttpResponse<String>> login;
            Future<HttpResponse<String>> scheduled;
            try (HeldLock lock = HeldLock.on("LOCK TABLE member_sessions IN SHARE MODE")) {
                login = pool.submit(WithdrawalTest.this::login);
                lock.awaitWaiters(1);
                scheduled = pool.submit(() -> schedule(CODE));
                lock.awaitWaiters(2);
            }

            assertThat(status(login)).as("로그인").isEqualTo(200);
            assertThat(status(scheduled)).as("예약").isEqualTo(200);
            assertThat(jdbc.queryForList("SELECT revoke_reason FROM member_sessions", String.class)).containsOnly("WITHDRAWAL").hasSize(3);
            assertThat(activeTokens()).isZero();
            assertThat(me("Bearer " + f.body(login.get()).get("accessToken").asString())).as("로그인이 받은 토큰").isEqualTo(401);
        }

        @Test
        @DisplayName("예약이 먼저면 로그인은 기다렸다가 409 WITHDRAWAL_PENDING이고 세션이 생기지 않는다")
        void scheduleBeforeLogin() throws Exception {
            Future<HttpResponse<String>> login;
            Future<HttpResponse<String>> scheduled;
            try (HeldLock lock = HeldLock.on(lockToken(session))) {
                scheduled = pool.submit(() -> schedule(CODE));
                lock.awaitWaiters(1);
                login = pool.submit(WithdrawalTest.this::login);
                lock.awaitWaiters(2);
            }

            assertThat(status(scheduled)).as("예약").isEqualTo(200);
            f.assertError(login.get(10, TimeUnit.SECONDS), 409, "WITHDRAWAL_PENDING");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM member_sessions WHERE revoked_at IS NULL", Integer.class)).isZero();
        }

        @Test
        @DisplayName("갱신이 먼저면 예약은 기다렸다가 갱신이 만든 토큰까지 폐기한다")
        void refreshFirst() throws Exception {
            Future<?> refreshed;
            Future<HttpResponse<String>> scheduled;
            try (HeldLock lock = HeldLock.on(lockToken(session))) {
                refreshed = pool.submit(() -> memberSessionService.refresh(refresh, null));
                lock.awaitWaiters(1);
                scheduled = pool.submit(() -> schedule(CODE));
                lock.awaitWaiters(2);
            }

            assertThat(refreshed.get(10, TimeUnit.SECONDS) != null).as("갱신").isTrue();
            assertThat(status(scheduled)).as("예약").isEqualTo(200);
            assertThat(activeTokens()).isZero();
        }

        @Test
        @DisplayName("예약이 먼저면 갱신은 기다렸다가 401이고 새 토큰이 생기지 않는다")
        void scheduleBeforeRefresh() throws Exception {
            Future<?> refreshed;
            Future<HttpResponse<String>> scheduled;
            try (HeldLock lock = HeldLock.on(lockToken(session))) {
                scheduled = pool.submit(() -> schedule(CODE));
                lock.awaitWaiters(1);
                refreshed = pool.submit(() -> memberSessionService.refresh(refresh, null));
                lock.awaitWaiters(2);
            }

            assertThat(status(scheduled)).as("예약").isEqualTo(200);
            assertThatThrownBy(() -> refreshed.get(10, TimeUnit.SECONDS)).cause()
                    .isInstanceOf(ApiException.class).extracting("code").isEqualTo("SESSION_UNAVAILABLE");
            assertThat(activeTokens()).isZero();
        }

        @Test
        @DisplayName("비밀번호 재설정이 먼저면 예약은 기다렸다가 401이고 계정은 활성으로 남는다")
        void resetFirst() throws Exception {
            String link = resetLink();
            Future<HttpResponse<String>> reset;
            Future<HttpResponse<String>> scheduled;
            try (HeldLock lock = HeldLock.on(lockToken(session))) {
                reset = pool.submit(() -> reset(link));
                lock.awaitWaiters(1);
                scheduled = pool.submit(() -> schedule(CODE));
                lock.awaitWaiters(2);
            }

            assertThat(status(reset)).as("재설정").isEqualTo(204);
            f.assertError(scheduled.get(10, TimeUnit.SECONDS), 401, "SESSION_UNAVAILABLE");
            assertThat(accountStatus()).isEqualTo("ACTIVE");
        }

        @Test
        @DisplayName("예약이 먼저면 재설정은 기다렸다가 성공하고 예약 상태와 마감은 그대로다")
        void scheduleBeforeReset() throws Exception {
            String link = resetLink();
            Future<HttpResponse<String>> reset;
            Future<HttpResponse<String>> scheduled;
            try (HeldLock lock = HeldLock.on(lockToken(session))) {
                scheduled = pool.submit(() -> schedule(CODE));
                lock.awaitWaiters(1);
                reset = pool.submit(() -> reset(link));
                lock.awaitWaiters(2);
            }

            assertThat(status(scheduled)).as("예약").isEqualTo(200);
            assertThat(status(reset)).as("재설정").isEqualTo(204);
            assertThat(jdbc.queryForMap("SELECT * FROM accounts")).containsEntry("status", "WITHDRAWAL_PENDING")
                    .containsEntry("withdrawal_requested_at", ts(NOW)).containsEntry("purge_after", ts(NOW.plus(Duration.ofDays(30))))
                    .containsEntry("auth_version", 3L);
        }

        /** 예약이 잠그는 자리마다 세워 두고 그 사이 시계를 만료 정각으로 옮긴다. 시각을 어느 잠금보다 먼저 읽으면 그 자리에서 통과한다. */
        @ParameterizedTest(name = "{0} 만료, {1} 대기")
        @CsvSource({"코드, 계정", "코드, 현재 세션", "코드, 코드", "코드, 다른 세션", "코드, 갱신 토큰",
                "세션, 계정", "세션, 현재 세션", "세션, 코드", "세션, 다른 세션", "세션, 갱신 토큰"})
        @DisplayName("잠금을 기다리는 사이 세션이나 코드가 만료되면 예약되지 않는다")
        void expiresWhileWaiting(String expiring, String waitingFor) throws Exception {
            Instant expiresAt = NOW.plusSeconds(300);
            boolean code = expiring.equals("코드");
            jdbc.update("UPDATE " + (code ? "email_verifications SET expires_at" : "member_sessions SET idle_expires_at") + " = ? WHERE id = ?",
                    ts(expiresAt), code ? challenge : session);
            String sql = switch (waitingFor) {
                case "계정" -> lockAccount();
                case "현재 세션" -> "SELECT id FROM member_sessions WHERE id = '" + session + "' FOR UPDATE";
                case "코드" -> "SELECT id FROM email_verifications FOR UPDATE";
                case "다른 세션" -> "SELECT id FROM member_sessions WHERE id = '" + otherSession + "' FOR UPDATE";
                default -> lockToken(otherSession);
            };
            List<String> before = snapshot();
            Future<HttpResponse<String>> scheduled;
            try (HeldLock lock = HeldLock.on(sql)) {
                scheduled = pool.submit(() -> schedule(CODE));
                lock.awaitWaiters(1);
                clock.set(expiresAt);
            }

            f.assertError(scheduled.get(10, TimeUnit.SECONDS), code ? 409 : 401, code ? "EMAIL_CHALLENGE_UNAVAILABLE" : "SESSION_UNAVAILABLE");
            assertThat(snapshot()).isEqualTo(before);
        }

        private int status(Future<HttpResponse<String>> response) throws Exception {
            return response.get(10, TimeUnit.SECONDS).statusCode();
        }

        private String lockAccount() {
            return "SELECT id FROM accounts WHERE id = '" + account + "' FOR NO KEY UPDATE";
        }

        private String lockToken(UUID of) {
            return "SELECT id FROM member_refresh_tokens WHERE session_id = '" + of + "' FOR UPDATE";
        }

        private String resetLink() {
            LinkToken link = LinkToken.generate(UUID.randomUUID());
            verification(link.verificationId(), "PASSWORD_RESET", null, digester.digest(link));
            return link.value();
        }

        private HttpResponse<String> reset(String link) throws Exception {
            return f.send("POST", "/auth/password-resets", null, "{\"token\":\"" + link + "\",\"password\":\"new password 5678\"}");
        }
    }

    // ---- 데이터 준비

    private UUID session(UUID accountId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO member_sessions (id, account_id, created_at, last_seen_at, idle_expires_at, absolute_expires_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", id, accountId, ts(NOW), ts(NOW), ts(NOW.plus(Duration.ofDays(7))), ts(NOW.plus(Duration.ofDays(30))));
        return id;
    }

    private String refreshToken(UUID sessionId) {
        RandomToken token = RandomToken.generate();
        jdbc.update("INSERT INTO member_refresh_tokens (id, session_id, token_hash, status, issued_at, expires_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                UUID.randomUUID(), sessionId, token.hash(), ts(NOW), ts(NOW.plus(Duration.ofDays(7))));
        return token.value();
    }

    /** 이 계정에 묶인 활성 코드나 링크. 10분 뒤 만료한다. */
    private void verification(UUID id, String purpose, UUID sessionId, byte[] digest) {
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, session_id, email, secret_digest, send_status, "
                        + "send_deadline_at, accepted_at, issued_at, expires_at) VALUES (?, ?, 'ACCOUNT', ?, ?, ?, ?, 'ACCEPTED', ?, ?, ?, ?)",
                id, purpose, account, sessionId, account + "@example.com", digest, ts(NOW), ts(NOW), ts(NOW), ts(NOW.plus(Duration.ofMinutes(10))));
    }

    // ---- 요청과 DB 조회

    private HttpResponse<String> schedule(String code) throws Exception {
        return schedule(session, code);
    }

    private HttpResponse<String> schedule(UUID from, String code) throws Exception {
        return f.send("POST", PATH, bearer(from), body(challenge, code));
    }

    private static String body(UUID challengeId, String code) {
        return "{\"challengeId\":\"" + challengeId + "\",\"code\":\"" + code + "\"}";
    }

    private String bearer(UUID from) {
        return "Bearer " + issuer.issue(account, from, profile, 1, NOW, NOW.plus(Duration.ofDays(1))).value();
    }

    private HttpResponse<String> login() throws Exception {
        return send("POST", "/auth/session", null, "{\"email\":\"" + account + "@example.com\",\"password\":\"" + PASSWORD + "\"}");
    }

    /** 허용한 출처와 쿠키를 넣는다. SocialFixture.send는 둘 다 넣지 않는다. */
    private HttpResponse<String> send(String method, String path, String cookie, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
                .header("Content-Type", "application/json").header("Origin", "http://web.test")
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        if (cookie != null) {
            builder.header("Cookie", cookie);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private int me(String bearer) throws Exception {
        return f.send("GET", "/me/account", bearer, null).statusCode();
    }

    private int visibleTo(String viewer) throws Exception {
        return f.send("GET", "/profiles/" + profile, viewer, null).statusCode();
    }

    private String accountStatus() {
        return jdbc.queryForObject("SELECT status FROM accounts WHERE id = ?", String.class, account);
    }

    private long authVersion() {
        return jdbc.queryForObject("SELECT auth_version FROM accounts WHERE id = ?", Long.class, account);
    }

    private int failedAttempts() {
        return jdbc.queryForObject("SELECT failed_attempts FROM email_verifications WHERE id = ?", Integer.class, challenge);
    }

    private int activeTokens() {
        return jdbc.queryForObject("SELECT count(*) FROM member_refresh_tokens WHERE status = 'ACTIVE'", Integer.class);
    }

    private List<String> rows(String table, String condition, Object... args) {
        return jdbc.queryForList("SELECT t::text FROM " + table + " t WHERE " + condition + " ORDER BY 1", String.class, args);
    }

    /** 예약이 바꿀 수 있는 표 전체 */
    private List<String> snapshot() {
        return Stream.of("accounts", "profiles", "member_sessions", "member_refresh_tokens", "email_verifications")
                .flatMap(table -> rows(table, "true").stream()).toList();
    }
}
