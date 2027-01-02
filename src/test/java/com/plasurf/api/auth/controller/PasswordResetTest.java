package com.plasurf.api.auth.controller;

import static com.plasurf.api.social.controller.SocialFixture.ts;
import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.auth.entity.LinkToken;
import com.plasurf.api.auth.entity.SourceAddress;
import com.plasurf.api.auth.service.EmailCodeDigester;
import com.plasurf.api.auth.service.MemberLoginService;
import com.plasurf.api.auth.service.MemberSessionService;
import com.plasurf.api.auth.service.PasswordHasher;
import com.plasurf.api.auth.service.WithdrawalRecoveryService;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.common.token.WithdrawalRecoveryTokens;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 메일 링크로 회원 비밀번호를 설정하는 두 API를 실제 서버와 DB로 확인한다. 링크 발급 API가 아직 없어 링크 행은 직접 넣는다.
 * 주의: 토큰, 비밀번호, 오류 본문이 실패 출력에 나오지 않게 고정 설명을 쓴다(SocialFixture.assertError).
 * 기준: plasurf-docs design/api/authentication.md "회원 비밀번호 설정 링크 사전 확인", "새 비밀번호 설정",
 *       design/authentication.md "비밀번호 설정과 재설정", design/api/openapi/member/account-recovery.yaml validatePasswordResetLink,
 *       setPasswordFromLink, plasurf-docs f668bc8 design/data-model.md member_sessions(revoke_reason PASSWORD_RESET)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("비밀번호 재설정 링크")
class PasswordResetTest {

    private static final String OLD_PASSWORD = "old password 1234";
    private static final String NEW_PASSWORD = "new password 5678";
    private static final List<String> TABLES =
            List.of("accounts", "password_credentials", "email_verifications", "member_sessions", "member_refresh_tokens");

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
    FixedTestClock.Adjustable clock;

    @Autowired
    MemberLoginService memberLoginService;

    @Autowired
    MemberSessionService memberSessionService;

    @Autowired
    WithdrawalRecoveryService withdrawalRecoveryService;

    @Autowired
    WithdrawalRecoveryTokens withdrawalRecoveryTokens;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private SocialFixture f;
    private UUID account;
    private UUID profile;
    /** 갱신 토큰이 있는 열린 세션 둘 */
    private UUID session;
    private UUID otherSession;
    private String refresh;
    private LinkToken link;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        clear();
        account = f.account("ACTIVE");
        profile = f.profile(account, "PUBLIC");
        jdbc.update("INSERT INTO password_credentials (account_id, password_hash, created_at, updated_at) VALUES (?, ?, ?, ?)",
                account, passwordHasher.hash(OLD_PASSWORD), ts(NOW), ts(NOW));
        session = session(account);
        refresh = refreshToken(session);
        otherSession = session(account);
        refreshToken(otherSession);
        link = link(account, NOW.plus(Duration.ofMinutes(30)));
    }

    @AfterEach
    void clear() {
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM login_throttles");
        jdbc.update("DELETE FROM password_credentials");
        f.clear();
        clock.reset();
    }

    @Nested
    @DisplayName("사전 확인은")
    class Validation {

        @Test
        @DisplayName("쓸 수 있는 링크면 200 { expiresAt }이고 캐시 금지, 두 번 불러도 같고 링크 행을 바꾸지 않는다")
        void returnsExpiry() throws Exception {
            Map<String, List<String>> before = snapshot();

            HttpResponse<String> first = validate(body(link.value()));
            HttpResponse<String> second = validate(body(link.value()));

            assertThat(first.statusCode()).isEqualTo(200);
            f.assertNoStore(first);
            assertThat(Instant.parse(f.body(first).get("expiresAt").asString())).isEqualTo(NOW.plus(Duration.ofMinutes(30)));
            assertThat(second.body()).isEqualTo(first.body());
            assertThat(snapshot()).isEqualTo(before);
        }

        @Test
        @DisplayName("복구 마감 전의 탈퇴 예약 계정은 쓸 수 있다")
        void withdrawalPending() throws Exception {
            scheduleWithdrawal(NOW.plusSeconds(1));

            assertThat(validate(body(link.value())).statusCode()).isEqualTo(200);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"없는 링크", "형식이 틀린 토큰", "다른 비밀", "미활성", "만료 정각", "소비됨", "폐기됨", "다른 용도",
                "등록 이메일 변경", "파기 중 계정", "탈퇴한 계정", "복구 마감 정각"})
        @DisplayName("쓸 수 없는 링크는 모두 404 LINK_INVALID이고 아무것도 바꾸지 않는다")
        void rejects(String reason) throws Exception {
            String token = spoil(reason);
            Map<String, List<String>> before = snapshot();

            f.assertError(validate(body(token)), 404, "LINK_INVALID");
            assertThat(snapshot()).isEqualTo(before);
        }

        /** 재설정이 아닌 행은 비밀이 맞아도 계정을 읽지 않고 404다(PR #91 자동 리뷰 2회차). 제출도 같은 조회를 쓴다. */
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"SIGNUP", "PROFILE_DELETE"})
        @DisplayName("다른 용도 행의 ID와 비밀로 만든 토큰은 404 LINK_INVALID")
        void rejectsOtherPurpose(String purpose) throws Exception {
            String token = otherPurposeToken(purpose);
            Map<String, List<String>> before = snapshot();

            f.assertError(validate(body(token)), 404, "LINK_INVALID");
            f.assertError(reset(token, NEW_PASSWORD), 404, "LINK_INVALID");
            assertThat(snapshot()).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"{}", "{\"token\":null}", "{\"token\":123}", "{\"token\":[\"a\"]}"})
        @DisplayName("토큰이 없거나 문자열이 아니면 400 VALIDATION_FAILED")
        void rejectsMalformedBody(String raw) throws Exception {
            f.assertError(validate(raw), 400, "VALIDATION_FAILED");
        }
    }

    @Nested
    @DisplayName("새 비밀번호 설정이 성공하면 204이고")
    class Reset {

        @Test
        @DisplayName("해시를 바꾸고 링크를 소비하며, 계정의 열린 세션과 ACTIVE 갱신 토큰을 모두 폐기하고 auth_version을 올린다")
        void resets() throws Exception {
            clock.set(NOW.plusSeconds(60));
            Instant now = clock.instant();
            UUID revoked = session(account);
            jdbc.update("UPDATE member_sessions SET revoked_at = ?, revoke_reason = 'LOGOUT' WHERE id = ?", ts(NOW), revoked);
            jdbc.update("INSERT INTO member_refresh_tokens (id, session_id, token_hash, status, issued_at, expires_at, consumed_at) "
                    + "VALUES (?, ?, ?, 'USED', ?, ?, ?)", UUID.randomUUID(), session, RandomToken.generate().hash(), ts(NOW), ts(NOW.plusSeconds(600)), ts(NOW));
            UUID stranger = f.account("ACTIVE");
            refreshToken(session(stranger));
            List<String> untouched = rows("member_sessions", "account_id <> ? OR id = ?", account, revoked);
            List<String> untouchedTokens = rows("member_refresh_tokens", "session_id NOT IN (?, ?) OR status <> 'ACTIVE'", session, otherSession);

            HttpResponse<String> res = reset(link.value(), NEW_PASSWORD);

            assertThat(res.statusCode()).isEqualTo(204);
            f.assertNoStore(res);
            assertThat(passwordHasher.matches(NEW_PASSWORD, passwordHash())).isTrue();
            assertThat(jdbc.queryForMap("SELECT updated_at FROM password_credentials WHERE account_id = ?", account)).containsEntry("updated_at", ts(now));
            assertThat(jdbc.queryForMap("SELECT verified_at, consumed_at, invalidated_at, failed_attempts, expires_at FROM email_verifications"))
                    .containsEntry("verified_at", ts(now)).containsEntry("consumed_at", ts(now)).containsEntry("invalidated_at", null)
                    .containsEntry("failed_attempts", 0).containsEntry("expires_at", ts(NOW.plus(Duration.ofMinutes(30))));
            assertThat(jdbc.queryForList("SELECT revoked_at, revoke_reason FROM member_sessions WHERE id IN (?, ?)", session, otherSession))
                    .containsOnly(Map.of("revoked_at", ts(now), "revoke_reason", "PASSWORD_RESET")).hasSize(2);
            assertThat(jdbc.queryForList("SELECT status, revoked_at FROM member_refresh_tokens WHERE session_id IN (?, ?) AND status <> 'USED'",
                    session, otherSession)).containsOnly(Map.of("status", "REVOKED", "revoked_at", ts(now))).hasSize(2);
            assertThat(rows("member_sessions", "account_id <> ? OR id = ?", account, revoked)).isEqualTo(untouched);
            assertThat(rows("member_refresh_tokens", "session_id NOT IN (?, ?) OR status <> 'REVOKED'", session, otherSession))
                    .isEqualTo(untouchedTokens);
            assertThat(jdbc.queryForMap("SELECT status, auth_version, updated_at FROM accounts WHERE id = ?", account))
                    .containsEntry("status", "ACTIVE").containsEntry("auth_version", 2L).containsEntry("updated_at", ts(now));
            assertThat(jdbc.queryForObject("SELECT auth_version FROM accounts WHERE id = ?", Long.class, stranger)).isEqualTo(1L);
        }

        @Test
        @DisplayName("이전 Access JWT와 갱신 토큰은 거절되고, 새 비밀번호로 로그인되며 이전 비밀번호는 401이다")
        void oldCredentialsStop() throws Exception {
            String bearer = "Bearer " + issuer.issue(account, session, profile, 1, NOW, NOW.plus(Duration.ofMinutes(5))).value();
            assertThat(me(bearer).statusCode()).as("재설정 전에는 쓸 수 있다").isEqualTo(200);

            assertThat(reset(link.value(), NEW_PASSWORD).statusCode()).isEqualTo(204);

            assertThat(me(bearer).statusCode()).isEqualTo(401);
            assertThatThrownBy(() -> memberSessionService.refresh(refresh, null))
                    .isInstanceOf(ApiException.class).extracting("code").isEqualTo("SESSION_UNAVAILABLE");
            assertThatThrownBy(() -> login(OLD_PASSWORD))
                    .isInstanceOf(ApiException.class).extracting("code").isEqualTo("INVALID_CREDENTIALS");
            assertThat(me("Bearer " + login(NEW_PASSWORD).login().accessToken()).statusCode()).as("새 비밀번호로 로그인한 토큰").isEqualTo(200);
        }

        @Test
        @DisplayName("비밀번호가 없는 소셜 전용 계정은 첫 비밀번호를 만든다")
        void createsFirstPassword() throws Exception {
            jdbc.update("DELETE FROM password_credentials");

            assertThat(reset(link.value(), NEW_PASSWORD).statusCode()).isEqualTo(204);

            assertThat(passwordHasher.matches(NEW_PASSWORD, passwordHash())).isTrue();
            assertThat(jdbc.queryForMap("SELECT created_at, updated_at FROM password_credentials"))
                    .containsEntry("created_at", ts(NOW)).containsEntry("updated_at", ts(NOW));
        }

        @Test
        @DisplayName("복구 마감 전의 탈퇴 예약 계정은 성공하고 상태와 purge_after는 그대로다")
        void keepsWithdrawal() throws Exception {
            scheduleWithdrawal(NOW.plusSeconds(1));

            assertThat(reset(link.value(), NEW_PASSWORD).statusCode()).isEqualTo(204);

            assertThat(jdbc.queryForMap("SELECT status, withdrawal_requested_at, purge_after, auth_version FROM accounts WHERE id = ?", account))
                    .containsEntry("status", "WITHDRAWAL_PENDING").containsEntry("withdrawal_requested_at", ts(NOW))
                    .containsEntry("purge_after", ts(NOW.plusSeconds(1))).containsEntry("auth_version", 2L);
        }

        @Test
        @DisplayName("같은 링크를 다시 쓰면 404 LINK_INVALID")
        void onlyOnce() throws Exception {
            assertThat(reset(link.value(), NEW_PASSWORD).statusCode()).isEqualTo(204);
            Map<String, List<String>> before = snapshot();

            f.assertError(reset(link.value(), "another password 9"), 404, "LINK_INVALID");
            assertThat(snapshot()).isEqualTo(before);
        }

        @Test
        @DisplayName("토큰, 비밀번호, 이메일을 로그에 남기지 않는다")
        void keepsSecretsOutOfLogs(CapturedOutput output) throws Exception {
            LogCheck logs = LogCheck.fromNow(output);

            reset(link.value(), "short");
            reset("x".repeat(64), NEW_PASSWORD);
            validate(body(link.value()));
            reset(link.value(), NEW_PASSWORD);

            logs.lacks("재설정 토큰", link.value()).lacks("새 비밀번호", NEW_PASSWORD)
                    .lacks("짧은 비밀번호", "short\"").lacks("이메일", account + "@example.com");
        }
    }

    @Nested
    @DisplayName("새 비밀번호 설정이 실패하면")
    class Rejected {

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"없는 링크", "형식이 틀린 토큰", "다른 비밀", "미활성", "만료 정각", "소비됨", "폐기됨", "다른 용도",
                "등록 이메일 변경", "파기 중 계정", "탈퇴한 계정", "복구 마감 정각"})
        @DisplayName("쓸 수 없는 링크는 비밀번호가 정책에 어긋나도 404 LINK_INVALID이고 아무것도 바꾸지 않는다")
        void rejectsLink(String reason) throws Exception {
            String token = spoil(reason);
            Map<String, List<String>> before = snapshot();

            f.assertError(reset(token, NEW_PASSWORD), 404, "LINK_INVALID");
            f.assertError(reset(token, "short"), 404, "LINK_INVALID");
            assertThat(snapshot()).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"short", "1q2w3e4r5t"})
        @DisplayName("정책 위반은 400 PASSWORD_INVALID와 fieldErrors.password이고, 아무것도 바꾸지 않아 같은 링크로 다시 제출할 수 있다")
        void rejectsPassword(String password) throws Exception {
            Map<String, List<String>> before = snapshot();

            HttpResponse<String> res = reset(link.value(), password);

            f.assertError(res, 400, "PASSWORD_INVALID");
            JsonNode fieldErrors = f.body(res).get("fieldErrors");
            assertThat(fieldErrors).hasSize(1);
            assertThat(fieldErrors.get(0).get("field").asString()).isEqualTo("password");
            assertThat(snapshot()).isEqualTo(before);
            assertThat(validate(body(link.value())).statusCode()).as("사전 확인").isEqualTo(200);
            assertThat(reset(link.value(), NEW_PASSWORD).statusCode()).as("같은 링크로 다시 제출").isEqualTo(204);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"{}", "{\"token\":\"TOKEN\"}", "{\"password\":\"new password 5678\"}", "{\"token\":\"TOKEN\",\"password\":null}",
                "{\"token\":\"TOKEN\",\"password\":12345678901}", "{\"token\":1,\"password\":\"new password 5678\"}"})
        @DisplayName("토큰이나 비밀번호가 없거나 문자열이 아니면 400 VALIDATION_FAILED")
        void rejectsMalformedBody(String raw) throws Exception {
            Map<String, List<String>> before = snapshot();

            f.assertError(send("/auth/password-resets", raw.replace("TOKEN", link.value())), 400, "VALIDATION_FAILED");
            assertThat(snapshot()).isEqualTo(before);
        }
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
        @DisplayName("같은 링크로 두 번 제출하면 계정 잠금에서 기다렸다가 하나만 204, 나머지는 404")
        void sameLinkTwice() throws Exception {
            Future<HttpResponse<String>> first;
            Future<HttpResponse<String>> second;
            try (HeldLock lock = HeldLock.on(lockAccount())) {
                first = pool.submit(() -> reset(link.value(), NEW_PASSWORD));
                second = pool.submit(() -> reset(link.value(), "another password 9"));
                lock.awaitWaiters(2);
            }

            assertThat(List.of(first.get().statusCode(), second.get().statusCode())).containsExactlyInAnyOrder(204, 404);
            String winner = first.get().statusCode() == 204 ? NEW_PASSWORD : "another password 9";
            assertThat(passwordHasher.matches(winner, passwordHash())).isTrue();
            assertThat(jdbc.queryForObject("SELECT auth_version FROM accounts WHERE id = ?", Long.class, account)).isEqualTo(2L);
        }

        /**
         * 잠금 하나를 얻을 때마다 검사하면 뒤 잠금을 기다리는 동안 만료된 링크가 통과한다(PR #84 리뷰). 잠금마다 그 자리에서 기다리게 하고
         * 그 사이 시계를 링크 만료 정각으로 옮긴다.
         */
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"accounts", "email_verifications", "member_sessions", "member_refresh_tokens"})
        @DisplayName("어느 잠금을 기다리는 동안 링크가 만료돼도 404이고 아무것도 바꾸지 않는다")
        void linkExpiresWhileWaiting(String table) throws Exception {
            jdbc.update("UPDATE email_verifications SET expires_at = ?", ts(NOW.plusSeconds(300)));
            expiresWhileWaiting(table);
        }

        /** 마감은 잠금을 모두 얻은 뒤 마지막으로 확인한다(PR #84 리뷰). 링크 만료는 마감보다 뒤로 둬 마감만 지나게 한다. */
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"accounts", "email_verifications", "member_sessions", "member_refresh_tokens"})
        @DisplayName("어느 잠금을 기다리는 동안 탈퇴 복구 마감이 지나도 404이고 아무것도 바꾸지 않는다")
        void deadlinePassesWhileWaiting(String table) throws Exception {
            scheduleWithdrawal(NOW.plusSeconds(300));
            expiresWhileWaiting(table);
        }

        /** 비밀이 틀린 토큰으로 계정과 세션 잠금을 쥐지 못하게 한다. 링크 ID만 알면 그 계정의 쓰기를 붙잡을 수 있었다(PR #91 자동 리뷰 1회차). */
        @Test
        @DisplayName("비밀이 틀린 토큰은 계정 잠금을 기다리지 않고 바로 404")
        void wrongSecretSkipsLocks() throws Exception {
            try (HeldLock lock = HeldLock.on(lockAccount())) {
                Future<HttpResponse<String>> reset = pool.submit(() -> reset(LinkToken.generate(link.verificationId()).value(), NEW_PASSWORD));

                f.assertError(reset.get(3, TimeUnit.SECONDS), 404, "LINK_INVALID");
            }
        }

        @Test
        @DisplayName("갱신이 세션을 먼저 잠그면 기다렸다가, 갱신이 커밋한 후속 갱신 토큰까지 폐기한다")
        void revokesTokenRotatedMeanwhile() throws Exception {
            UUID successor = UUID.randomUUID();
            Future<HttpResponse<String>> reset;
            try (HeldLock lock = HeldLock.on("SELECT id FROM member_sessions WHERE id = '" + session + "' FOR UPDATE")) {
                reset = pool.submit(() -> reset(link.value(), NEW_PASSWORD));
                lock.awaitWaiters(1);
                lock.execute("UPDATE member_refresh_tokens SET status = 'USED', consumed_at = now() WHERE session_id = '" + session + "'");
                lock.execute("INSERT INTO member_refresh_tokens (id, session_id, token_hash, status, issued_at, expires_at) VALUES ('"
                        + successor + "', '" + session + "', '\\x" + "ab".repeat(32) + "', 'ACTIVE', now(), now() + interval '1 day')");
                lock.commit();
            }

            assertThat(reset.get().statusCode()).isEqualTo(204);
            assertThat(jdbc.queryForObject("SELECT status FROM member_refresh_tokens WHERE id = ?", String.class, successor)).isEqualTo("REVOKED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM member_refresh_tokens t JOIN member_sessions s ON s.id = t.session_id "
                    + "WHERE s.account_id = ? AND t.status = 'ACTIVE'", Integer.class, account)).isZero();
        }

        /**
         * 실제 갱신과 겹친다. 갱신이 세션 → 토큰 순으로 잠근 뒤 계정까지 잠그면, 계정 → 세션 순인 재설정과 교착된다.
         * 근거: plasurf-docs design/authentication.md "비밀번호 설정과 재설정"(모든 기존 회원 세션과 갱신 토큰 폐기)
         */
        @Test
        @DisplayName("갱신이 세션을 쥐고 있으면 재설정이 기다렸다가 둘 다 끝나고, 갱신이 만든 토큰도 폐기된다")
        void refreshFirst() throws Exception {
            Future<?> refreshed;
            Future<HttpResponse<String>> reset;
            try (HeldLock lock = HeldLock.on(lockTokenOfSession())) {
                refreshed = pool.submit(() -> memberSessionService.refresh(refresh, null));
                lock.awaitWaiters(1);
                reset = pool.submit(() -> reset(link.value(), NEW_PASSWORD));
                lock.awaitWaiters(2);
            }

            assertThat(refreshed.get(10, TimeUnit.SECONDS)).as("갱신").isNotNull();
            assertThat(reset.get(10, TimeUnit.SECONDS).statusCode()).as("재설정").isEqualTo(204);
            assertNoActiveToken();
        }

        /** 근거: plasurf-docs design/api/authentication.md "액세스 토큰 갱신"(폐기된 세션은 401 SESSION_UNAVAILABLE) */
        @Test
        @DisplayName("재설정이 계정과 세션을 쥐고 있으면 갱신이 기다렸다가 401 SESSION_UNAVAILABLE로 끝난다")
        void resetBeforeRefresh() throws Exception {
            Future<?> refreshed;
            Future<HttpResponse<String>> reset;
            try (HeldLock lock = HeldLock.on(lockTokenOfSession())) {
                reset = pool.submit(() -> reset(link.value(), NEW_PASSWORD));
                lock.awaitWaiters(1);
                refreshed = pool.submit(() -> memberSessionService.refresh(refresh, null));
                lock.awaitWaiters(2);
            }

            assertThat(reset.get(10, TimeUnit.SECONDS).statusCode()).as("재설정").isEqualTo(204);
            assertThatThrownBy(() -> refreshed.get(10, TimeUnit.SECONDS)).cause()
                    .isInstanceOf(ApiException.class).extracting("status", "code")
                    .containsExactly(HttpStatus.UNAUTHORIZED, "SESSION_UNAVAILABLE");
            assertNoActiveToken();
        }

        /** 재설정이 계정을 잠근 채 링크 잠금에서 멈춘 동안 철회가 들어온다. 근거: design/authentication.md "탈퇴 복구 인증" 3 */
        @Test
        @DisplayName("재설정이 먼저면 탈퇴 철회는 기다렸다가 401이고, 계정은 예약 상태로 남는다")
        void resetBeforeRecovery() throws Exception {
            String recoveryToken = pendingWithRecoveryToken();
            Future<HttpResponse<String>> reset;
            Future<?> recovery;
            try (HeldLock lock = HeldLock.on("SELECT id FROM email_verifications FOR UPDATE")) {
                reset = pool.submit(() -> reset(link.value(), NEW_PASSWORD));
                lock.awaitWaiters(1);
                recovery = pool.submit(() -> withdrawalRecoveryService.recover(recoveryToken));
                lock.awaitWaiters(2);
            }

            assertThat(reset.get(10, TimeUnit.SECONDS).statusCode()).as("재설정").isEqualTo(204);
            assertThatThrownBy(() -> recovery.get(10, TimeUnit.SECONDS)).cause()
                    .isInstanceOf(ApiException.class).extracting("code").isEqualTo("WITHDRAWAL_RECOVERY_UNAVAILABLE");
            assertThat(jdbc.queryForObject("SELECT status FROM accounts", String.class)).isEqualTo("WITHDRAWAL_PENDING");
            assertNoActiveToken();
        }

        /** 철회가 계정을 잠근 채 세션 INSERT에서 멈춘 동안 재설정이 들어온다. */
        @Test
        @DisplayName("탈퇴 철회가 먼저면 재설정은 기다렸다가 성공하고, 철회가 만든 세션도 폐기한다")
        void recoveryBeforeReset() throws Exception {
            String recoveryToken = pendingWithRecoveryToken();
            Future<?> recovery;
            Future<HttpResponse<String>> reset;
            try (HeldLock lock = HeldLock.on("LOCK TABLE member_sessions IN SHARE MODE")) {
                recovery = pool.submit(() -> withdrawalRecoveryService.recover(recoveryToken));
                lock.awaitWaiters(1);
                reset = pool.submit(() -> reset(link.value(), NEW_PASSWORD));
                lock.awaitWaiters(2);
            }

            assertThat(recovery.get(10, TimeUnit.SECONDS)).as("철회").isNotNull();
            assertThat(reset.get(10, TimeUnit.SECONDS).statusCode()).as("재설정").isEqualTo(204);
            assertThat(jdbc.queryForMap("SELECT status, auth_version FROM accounts")).containsEntry("status", "ACTIVE").containsEntry("auth_version", 2L);
            assertThat(jdbc.queryForList("SELECT revoke_reason FROM member_sessions", String.class)).containsOnly("PASSWORD_RESET").hasSize(3);
            assertNoActiveToken();
        }

        private String pendingWithRecoveryToken() {
            Instant deadline = NOW.plus(Duration.ofDays(30));
            scheduleWithdrawal(deadline);
            return withdrawalRecoveryTokens.issue(account, 1, NOW, deadline).value();
        }

        private String lockTokenOfSession() {
            return "SELECT id FROM member_refresh_tokens WHERE session_id = '" + session + "' FOR UPDATE";
        }

        private void assertNoActiveToken() {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM member_refresh_tokens t JOIN member_sessions s ON s.id = t.session_id "
                    + "WHERE s.account_id = ? AND t.status = 'ACTIVE'", Integer.class, account)).isZero();
        }

        private void expiresWhileWaiting(String table) throws Exception {
            Map<String, List<String>> before = snapshot();
            Future<HttpResponse<String>> reset;
            try (HeldLock lock = HeldLock.on(lockSql(table))) {
                reset = pool.submit(() -> reset(link.value(), NEW_PASSWORD));
                lock.awaitWaiters(1);
                clock.set(NOW.plusSeconds(300));
            }

            f.assertError(reset.get(), 404, "LINK_INVALID");
            assertThat(snapshot()).isEqualTo(before);
        }

        private String lockSql(String table) {
            return switch (table) {
                case "accounts" -> lockAccount();
                case "email_verifications" -> "SELECT id FROM email_verifications FOR UPDATE";
                case "member_sessions" -> "SELECT id FROM member_sessions WHERE id = '" + otherSession + "' FOR UPDATE";
                case "member_refresh_tokens" -> "SELECT id FROM member_refresh_tokens WHERE session_id = '" + otherSession + "' FOR UPDATE";
                default -> throw new IllegalArgumentException(table);
            };
        }

        private String lockAccount() {
            return "SELECT id FROM accounts WHERE id = '" + account + "' FOR NO KEY UPDATE";
        }
    }

    // ---- 데이터 준비

    /** 링크를 쓸 수 없게 바꾸고 제출할 토큰을 돌려준다. */
    private String spoil(String reason) {
        UUID linkId = link.verificationId();
        switch (reason) {
            case "없는 링크" -> {
                return LinkToken.generate(UUID.randomUUID()).value();
            }
            case "형식이 틀린 토큰" -> {
                return link.value().substring(1);
            }
            case "다른 비밀" -> {
                return LinkToken.generate(linkId).value();
            }
            case "미활성" -> owner.update("UPDATE email_verifications SET issued_at = NULL, expires_at = NULL WHERE id = ?", linkId);
            case "만료 정각" -> owner.update("UPDATE email_verifications SET expires_at = ? WHERE id = ?", ts(NOW), linkId);
            case "소비됨" -> owner.update("UPDATE email_verifications SET verified_at = ?, consumed_at = ? WHERE id = ?", ts(NOW), ts(NOW), linkId);
            case "폐기됨" -> owner.update("UPDATE email_verifications SET invalidated_at = ? WHERE id = ?", ts(NOW), linkId);
            case "다른 용도" -> owner.update("UPDATE email_verifications SET purpose = 'WITHDRAWAL_REQUEST' WHERE id = ?", linkId);
            case "등록 이메일 변경" -> owner.update("UPDATE accounts SET email = 'changed@example.com' WHERE id = ?", account);
            case "파기 중 계정" -> owner.update("UPDATE accounts SET status = 'PURGING', withdrawal_requested_at = ?, purge_after = ? WHERE id = ?",
                    ts(NOW.minus(Duration.ofDays(31))), ts(NOW.minus(Duration.ofDays(1))), account);
            case "탈퇴한 계정" -> owner.update("UPDATE accounts SET status = 'WITHDRAWN', withdrawal_requested_at = ?, purge_after = ?, "
                    + "withdrawn_at = ?, email = NULL, email_verified_at = NULL WHERE id = ?", ts(NOW), ts(NOW), ts(NOW), account);
            case "복구 마감 정각" -> scheduleWithdrawal(NOW);
            default -> throw new IllegalArgumentException(reason);
        }
        return link.value();
    }

    /**
     * 활성 코드 행 하나를 링크 토큰의 비밀로 넣는다. SIGNUP은 대상이 가입 세션, PROFILE_DELETE는 이 계정의 프로필이다.
     * 대상 ID를 계정 ID로 두면 대상 확인만으로는 거르지 못하므로, 용도로 걸러지는지 본다.
     */
    private String otherPurposeToken(String purpose) {
        LinkToken token = LinkToken.generate(UUID.randomUUID());
        boolean signup = purpose.equals("SIGNUP");
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, session_id, secret_digest, send_status, "
                        + "send_deadline_at, accepted_at, issued_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'ACCEPTED', ?, ?, ?, ?)",
                token.verificationId(), purpose, signup ? "SIGNUP_SESSION" : "PROFILE", signup ? account : profile, account + "@example.com",
                signup ? null : session, digester.digest(token), ts(NOW), ts(NOW), ts(NOW), ts(NOW.plus(Duration.ofMinutes(10))));
        return token.value();
    }

    private void scheduleWithdrawal(Instant purgeAfter) {
        owner.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = ?, purge_after = ? WHERE id = ?",
                ts(NOW), ts(purgeAfter), account);
    }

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

    /** 1분 전에 접수와 활성화를 마친 재설정 링크. 발급 당시 이메일은 계정의 지금 이메일이다. */
    private LinkToken link(UUID accountId, Instant expiresAt) {
        LinkToken token = LinkToken.generate(UUID.randomUUID());
        Instant issuedAt = NOW.minus(Duration.ofMinutes(1));
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, secret_digest, send_status, "
                        + "send_deadline_at, accepted_at, issued_at, expires_at) VALUES (?, 'PASSWORD_RESET', 'ACCOUNT', ?, ?, ?, 'ACCEPTED', ?, ?, ?, ?)",
                token.verificationId(), accountId, accountId + "@example.com", digester.digest(token), ts(issuedAt), ts(issuedAt), ts(issuedAt),
                ts(expiresAt));
        return token;
    }

    // ---- 요청과 DB 조회

    private static String body(String token) {
        return "{\"token\":\"" + token + "\"}";
    }

    private HttpResponse<String> validate(String body) throws Exception {
        return send("/auth/link-validations", body);
    }

    private HttpResponse<String> reset(String token, String password) throws Exception {
        return send("/auth/password-resets", "{\"token\":\"" + token + "\",\"password\":\"" + password + "\"}");
    }

    private HttpResponse<String> send(String path, String body) throws Exception {
        return f.send("POST", path, null, body);
    }

    private HttpResponse<String> me(String bearer) throws Exception {
        return f.send("GET", "/me/account", bearer, null);
    }

    /**
     * 로그인과 갱신은 서비스로 부른다. HTTP로 부르면 허용 출처 설정이 필요한데, 설정이 다른 테스트는 Spring 컨텍스트와 연결 풀이 하나 더 생긴다
     * (support/FixedTestClock). HTTP 응답은 MemberLoginTest와 MemberSessionControllerTest가 본다.
     */
    private MemberLoginService.SignedIn login(String password) {
        return (MemberLoginService.SignedIn) memberLoginService.login(account + "@example.com", password, SourceAddress.resolve(List.of(), "127.0.0.1"));
    }

    private String passwordHash() {
        return jdbc.queryForObject("SELECT password_hash FROM password_credentials WHERE account_id = ?", String.class, account);
    }

    private List<String> rows(String table, String condition, Object... args) {
        return jdbc.queryForList("SELECT t::text FROM " + table + " t WHERE " + condition + " ORDER BY 1", String.class, args);
    }

    /** 재설정이 바꿀 수 있는 표 전체 */
    private Map<String, List<String>> snapshot() {
        Map<String, List<String>> tables = new LinkedHashMap<>();
        TABLES.forEach(table -> tables.put(table, rows(table, "true")));
        return tables;
    }
}
