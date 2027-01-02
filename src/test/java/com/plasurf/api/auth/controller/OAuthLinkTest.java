package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.infra.oauth.OAuthClient;
import com.plasurf.api.infra.oauth.OAuthIdentification;
import com.plasurf.api.support.FakeOAuthProviders;
import com.plasurf.api.support.FakeOAuthProviders.FakeClient;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.OAuthApiTest;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import tools.jackson.databind.JsonNode;

/**
 * 소셜 계정 연결의 시작과 콜백. 공급자는 가짜다(support/FakeOAuthProviders). 로그인과 같은 판정은 OAuthStartTest, OAuthCallbackTest가 본다.
 * 기준: plasurf-docs design/api/authentication.md "소셜 계정 연결 시작", "소셜 인증 결과 처리", "콜백 처리 규칙",
 *       design/authentication.md "소셜 로그인과 연동", design/api/openapi/member/authentication.yaml startOAuthLink, completeOAuthFlow
 */
@DisplayName("소셜 계정 연결 API")
class OAuthLinkTest extends OAuthApiTest {

    private static final String SUBJECT = FakeOAuthProviders.SUBJECT;
    private static final Instant NOW = FixedTestClock.NOW;
    private static final Instant SOON = NOW.plusSeconds(60);
    private static final String RESULT_PAGE = "https://plasurf.com/auth/oauth/result?provider=kakao&result=";
    private static final String INSERT_IDENTITY =
            "INSERT INTO oauth_identities (id, account_id, provider, provider_subject, linked_at) VALUES (uuidv7(), ?, 'kakao', ?, now())";

    @Autowired
    AccessTokenIssuer issuer;

    @BeforeEach
    void setUp() {
        clear();
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Nested
    @DisplayName("시작")
    class Start {

        @Test
        @DisplayName("200 { authorizationUrl }, 캐시 금지, 10분 확인 쿠키. LINK와 세션 ID를 해시와 함께 저장한다")
        void storesLinkAttempt() throws Exception {
            Member member = member("first");

            HttpResponse<String> res = link(member, "kakao", "{\"returnPath\":\"/me\"}");

            assertThat(res.statusCode()).isEqualTo(200);
            JsonNode body = json.readTree(res.body());
            assertThat(body.propertyNames()).containsExactly("authorizationUrl");
            assertThat(body.get("authorizationUrl").asString()).startsWith("https://provider.test/authorize?state=");
            assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
            assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
            assertThat(cookies(res)).containsOnlyKeys(OAUTH);
            assertThat(cookies(res).get(OAUTH).attributes())
                    .containsExactlyInAnyOrder("Path=/api/v1", "Max-Age=600", "Secure", "HttpOnly", "SameSite=Lax");
            Map<String, Object> row = jdbc.queryForMap("SELECT * FROM member_oauth_requests");
            assertThat(row).containsEntry("provider", "kakao").containsEntry("purpose", "LINK")
                    .containsEntry("member_session_id", member.session()).containsEntry("return_path", "/me");
            assertThat((byte[]) row.get("state_hash")).isEqualTo(RandomToken.hashOf(kakao.started.state()));
            assertThat((byte[]) row.get("browser_binding_hash")).isEqualTo(RandomToken.hashOf(cookies(res).get(OAUTH).value()));
            assertThat((byte[]) row.get("oidc_nonce_hash")).isEqualTo(RandomToken.hashOf(kakao.started.nonce()));
            assertThat(((Timestamp) row.get("expires_at")).toInstant()).isEqualTo(NOW.plus(Duration.ofMinutes(10)));
        }

        @Test
        @DisplayName("로그인하지 않으면 본문과 출처보다 먼저 401")
        void requiresAuthentication() throws Exception {
            assertRejected(post(null, "kakao", "[]", "application/json", null), 401, "AUTHENTICATION_REQUIRED");
            assertRejected(post("Bearer not.a.jwt", "kakao", null, null, ORIGIN), 401, "AUTHENTICATION_REQUIRED");
        }

        @Test
        @DisplayName("폐기됐거나 만료 시각이 된 세션은 401 SESSION_UNAVAILABLE")
        void rejectsEndedSession() throws Exception {
            Member revoked = member("first");
            jdbc.update("UPDATE member_sessions SET revoked_at = ?, revoke_reason = 'LOGOUT' WHERE id = ?", ts(NOW), revoked.session());
            Member expired = member("second");
            expireAt(expired, NOW);

            assertRejected(link(revoked, "kakao", null), 401, "SESSION_UNAVAILABLE");
            assertRejected(link(expired, "kakao", null), 401, "SESSION_UNAVAILABLE");
        }

        @Test
        @DisplayName("탈퇴 예약 계정은 401, 삭제된 프로필의 토큰은 409")
        void rejectsAccountOrProfile() throws Exception {
            Member pending = member("first");
            withdraw(pending);
            Member deleted = member("second");
            jdbc.update("UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, visibility = NULL, deleted_at = ? "
                    + "WHERE account_id = ?", ts(NOW), deleted.account());

            assertRejected(link(pending, "kakao", null), 401, "SESSION_UNAVAILABLE");
            assertRejected(link(deleted, "kakao", null), 409, "PROFILE_UNAVAILABLE");
        }

        @Test
        @DisplayName("본문 400과 415, 출처 403, returnPath 400, 공급자 이름 400, 미설정 503 순서로 거절한다")
        void rejectsInOrder() throws Exception {
            String token = member("first").token();

            assertRejected(post(token, "kakao", "[]", "application/json", null), 400, "VALIDATION_FAILED");
            assertRejected(post(token, "kakao", "a=b", "application/x-www-form-urlencoded", ORIGIN), 415, "UNSUPPORTED_MEDIA_TYPE");
            assertRejected(post(token, "kakao", "{\"returnPath\":\"//evil\"}", "application/json", null), 403, "FORBIDDEN");
            assertRejected(post(token, "kakao", null, null, "http://evil.test"), 403, "FORBIDDEN");
            assertRejected(post(token, "naver", "{\"returnPath\":\"//evil\"}", "application/json", ORIGIN), 400, "VALIDATION_FAILED");
            assertRejected(post(token, "KAKAO", null, null, ORIGIN), 400, "VALIDATION_FAILED");
            assertRejected(post(token, "naver", null, null, ORIGIN), 503, "OAUTH_START_UNAVAILABLE");
        }

        @Test
        @DisplayName("저장이 실패하면 503이고 용도 LINK로 ERROR 로그를 남긴다")
        void insertFails(CapturedOutput output) throws Exception {
            Member member = member("first");
            LogCheck log = LogCheck.fromNow(output);

            withoutPrivilege("INSERT", "member_oauth_requests",
                    () -> assertRejected(link(member, "kakao", null), 503, "OAUTH_START_UNAVAILABLE"));

            log.hasLine("ERROR", "DB 오류로 OAuth 요청을 중단했다", "purpose=LINK", "stage=start");
        }

        @Test
        @DisplayName("계정 잠금을 기다리는 동안 로그아웃되면 401이고 저장하지 않는다")
        void rechecksSessionAfterLock() throws Exception {
            Member member = member("first");

            HttpResponse<String> res = whileHeld("SELECT 1 FROM accounts WHERE id = ? FOR NO KEY UPDATE", member.account(),
                    () -> link(member, "kakao", null), held -> {
                        revoke(held, member);
                        held.commit();
                    });

            assertRejected(res, 401, "SESSION_UNAVAILABLE");
        }
    }

    @Nested
    @DisplayName("콜백")
    class Callback {

        @Test
        @DisplayName("linked: 연결을 저장하고 확인 쿠키만 지운다. 세션은 그대로이고 그 소셜 계정으로 같은 계정에 로그인한다")
        void linksAndSignsIn() throws Exception {
            Member member = member("first");
            Attempt attempt = begin(member, "/me?tab=a");
            List<Map<String, Object>> sessions = jdbc.queryForList("SELECT * FROM member_sessions");

            HttpResponse<String> res = callback(attempt, "code=c1");

            assertResult(res, "linked&returnPath=%2Fme%3Ftab%3Da");
            assertThat(identityOwners()).containsExactly(member.account());
            assertThat(jdbc.queryForList("SELECT * FROM member_sessions")).isEqualTo(sessions);
            assertThat(count("member_refresh_tokens")).isZero();
            JsonNode account = json.readTree(send(HttpRequest.newBuilder(uri("/api/v1/me/account"))
                    .header("Authorization", member.token()).build()).body());
            assertThat(account.get("linkedProviders").valueStream().map(JsonNode::asString).toList()).containsExactly("kakao");

            HttpResponse<String> signedIn = callback(beginSignIn(), "code=c2");

            assertThat(signedIn.headers().firstValue("Location")).contains(RESULT_PAGE + "signedIn");
            assertThat(jdbc.queryForList("SELECT DISTINCT account_id FROM member_sessions", UUID.class))
                    .containsExactly(member.account());
            assertThat(count("member_sessions")).isEqualTo(2);
        }

        @Test
        @DisplayName("이미 같은 연결이면 linked이고 행은 그대로 1개다")
        void alreadyLinked() throws Exception {
            Member member = member("first");
            identity(member, SUBJECT);
            List<Map<String, Object>> before = identities();

            assertResult(callback(begin(member, null), "code=c1"), "linked");

            assertThat(identities()).isEqualTo(before);
        }

        @Test
        @DisplayName("다른 회원이 쓰는 소셜 계정이면 linkConflict이고 기존 연결을 보존한다")
        void takenByOtherMember() throws Exception {
            identity(member("first"), SUBJECT);
            Member second = member("second");
            List<Map<String, Object>> before = identities();

            assertResult(callback(begin(second, "/me"), "code=c1"), "linkConflict");

            assertThat(identities()).isEqualTo(before);
        }

        @Test
        @DisplayName("같은 공급자의 다른 소셜 계정이 이미 연결돼 있으면 linkConflict이고 기존 연결을 보존한다")
        void otherSubjectLinked() throws Exception {
            Member member = member("first");
            identity(member, "old-subject");
            List<Map<String, Object>> before = identities();

            assertResult(callback(begin(member, "/me"), "code=c1"), "linkConflict");

            assertThat(identities()).isEqualTo(before);
        }

        static Stream<Arguments> endings() {
            return Stream.of(
                    Arguments.of("로그아웃", "UPDATE member_sessions SET revoked_at = now(), revoke_reason = 'LOGOUT' WHERE account_id = ?"),
                    Arguments.of("탈퇴 예약(세션은 남음)", "UPDATE accounts SET status = 'WITHDRAWAL_PENDING', "
                            + "withdrawal_requested_at = now(), purge_after = now() + interval '30 days' WHERE id = ?"));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("endings")
        @DisplayName("시작한 세션이나 계정을 쓸 수 없으면 restartRequired이고 저장하지 않는다")
        void restartRequired(String name, String sql) throws Exception {
            Member member = member("first");
            Attempt attempt = begin(member, "/me");
            jdbc.update(sql, member.account());

            assertResult(callback(attempt, "code=c1"), "restartRequired");

            assertThat(count("oauth_identities")).isZero();
        }

        @ParameterizedTest
        @ValueSource(longs = {0, -1})
        @DisplayName("세션 만료 시각과 같으면 restartRequired, 직전이면 linked다")
        void sessionExpiryBoundary(long millisFromExpiry) throws Exception {
            Member member = member("first");
            Attempt attempt = begin(member, null);
            expireAt(member, SOON);
            clock.set(SOON.plusMillis(millisFromExpiry));

            assertResult(callback(attempt, "code=c1"), millisFromExpiry < 0 ? "linked" : "restartRequired");

            assertThat(count("oauth_identities")).isEqualTo(millisFromExpiry < 0 ? 1 : 0);
        }

        @ParameterizedTest
        @ValueSource(strings = {SUBJECT, "old-subject"})
        @DisplayName("끝난 세션이면 linked나 linkConflict보다 restartRequired가 먼저다")
        void sessionCheckedBeforeVerdict(String linked) throws Exception {
            Member member = member("first");
            identity(member, linked);
            Attempt attempt = begin(member, null);
            expireAt(member, NOW);

            assertResult(callback(attempt, "code=c1"), "restartRequired");
        }

        static Stream<Arguments> providerFailures() {
            Function<OAuthClient.CodeExchange, OAuthIdentification> unavailable = exchange -> new OAuthIdentification.Unavailable();
            Function<OAuthClient.CodeExchange, OAuthIdentification> rejected = exchange -> new OAuthIdentification.Rejected();
            return Stream.of(
                    Arguments.of("error=access_denied", null, "cancelled"),
                    Arguments.of("error=server_error", null, "providerUnavailable"),
                    Arguments.of("code=c1", unavailable, "providerUnavailable"),
                    Arguments.of("code=c1", rejected, "failed"));
        }

        @ParameterizedTest(name = "{0} -> {2}")
        @MethodSource("providerFailures")
        @DisplayName("취소, 장애, 거절은 연결 시도도 같은 결과이고 저장하지 않는다")
        void providerFails(String query, Function<OAuthClient.CodeExchange, OAuthIdentification> behavior, String result)
                throws Exception {
            Attempt attempt = begin(member("first"), "/me");
            if (behavior != null) {
                kakao.behavior = behavior;
            }

            assertResult(callback(attempt, query), result);

            assertThat(count("oauth_identities")).isZero();
        }

        @Test
        @DisplayName("저장 중 DB 오류는 failed다")
        void insertFails(CapturedOutput output) throws Exception {
            Attempt attempt = begin(member("first"), "/me");
            LogCheck log = LogCheck.fromNow(output);

            withoutPrivilege("INSERT", "oauth_identities", () -> assertResult(callback(attempt, "code=c1"), "failed"));

            log.hasLine("ERROR", "DB 오류로 OAuth 요청을 중단했다", "purpose=LINK", "stage=link");
        }

        @Test
        @DisplayName("state, 코드, 외부 식별자, 쿠키 값, 토큰, returnPath는 로그에 없다")
        void logsNoSecrets(CapturedOutput output) throws Exception {
            Member member = member("first");
            LogCheck log = LogCheck.fromNow(output);
            Attempt attempt = begin(member, "/private-path-77");

            callback(attempt, "code=secret-code-51");

            log.lacks("state", attempt.state()).lacks("인증 코드", "secret-code-51").lacks("외부 식별자", SUBJECT)
                    .lacks("확인 쿠키", attempt.cookie()).lacks("토큰", member.token().substring("Bearer ".length()))
                    .lacks("복귀 경로", "private-path-77");
        }
    }

    @Nested
    @DisplayName("동시 실행")
    class Concurrency {

        @Test
        @DisplayName("두 회원이 같은 식별자를 동시에 연결하면 하나만 linked, 다른 하나는 linkConflict다")
        void onlyOneLinks() throws Exception {
            Attempt first = begin(member("first"), null);
            Attempt second = begin(member("second"), null);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try (HeldLock held = HeldLock.on("LOCK TABLE oauth_identities IN SHARE MODE")) {
                List<Future<HttpResponse<String>>> sent = List.of(pool.submit(() -> callback(first, "code=c1")),
                        pool.submit(() -> callback(second, "code=c1")));
                held.awaitWaiters(2);
                held.commit();

                assertThat(List.of(location(sent.get(0).get(30, TimeUnit.SECONDS)), location(sent.get(1).get(30, TimeUnit.SECONDS))))
                        .containsExactlyInAnyOrder(RESULT_PAGE + "linked", RESULT_PAGE + "linkConflict");
            } finally {
                pool.shutdownNow();
            }
            assertThat(count("oauth_identities")).isEqualTo(1);
        }

        @ParameterizedTest
        @ValueSource(strings = {"expired", "revoked", "withdrawn"})
        @DisplayName("계정 잠금을 기다리는 동안 쓸 수 없게 되면 restartRequired다")
        void waitsForAccountLock(String change) throws Exception {
            Member member = member("first");
            Attempt attempt = begin(member, null);
            expireAt(member, SOON);

            HttpResponse<String> res = whileHeld("SELECT 1 FROM accounts WHERE id = ? FOR NO KEY UPDATE", member.account(),
                    () -> callback(attempt, "code=c1"), held -> {
                        switch (change) {
                            case "expired" -> clock.set(SOON);
                            case "revoked" -> revoke(held, member);
                            default -> held.execute("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', "
                                    + "withdrawal_requested_at = now(), purge_after = now() + interval '30 days' WHERE id = ?",
                                    member.account());
                        }
                        held.commit();
                    });

            assertResult(res, "restartRequired");
            assertThat(count("oauth_identities")).isZero();
        }

        @ParameterizedTest
        @ValueSource(strings = {"expired", "revoked"})
        @DisplayName("세션 잠금을 기다리는 동안 만료되거나 폐기되면 restartRequired다")
        void waitsForSessionLock(String change) throws Exception {
            Member member = member("first");
            Attempt attempt = begin(member, null);
            expireAt(member, SOON);

            HttpResponse<String> res = whileHeld("SELECT 1 FROM member_sessions WHERE id = ? FOR UPDATE", member.session(),
                    () -> callback(attempt, "code=c1"), held -> {
                        if (change.equals("expired")) {
                            clock.set(SOON);
                        } else {
                            revoke(held, member);
                        }
                        held.commit();
                    });

            assertResult(res, "restartRequired");
            assertThat(count("oauth_identities")).isZero();
        }

        /** 세션 행은 이미 잠겨 있어 이 대기 중에는 폐기가 끼어들 수 없다. 만료만 본다. */
        @ParameterizedTest(name = "커밋={0}, 만료={1}")
        @MethodSource("insertWaits")
        @DisplayName("INSERT가 같은 식별자의 트랜잭션을 기다린 뒤의 시각과 행으로 판정한다")
        void waitsForInsert(boolean otherCommits, boolean expires, String result) throws Exception {
            Member other = member("first");
            Member member = member("second");
            Attempt attempt = begin(member, null);
            expireAt(member, SOON);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            HttpResponse<String> res;
            try (HeldLock held = HeldLock.on(INSERT_IDENTITY, other.account(), SUBJECT)) {
                Future<HttpResponse<String>> waiting = pool.submit(() -> callback(attempt, "code=c1"));
                held.awaitWaiters(1);
                if (expires) {
                    clock.set(SOON);
                }
                if (otherCommits) {
                    held.commit();
                } else {
                    held.rollback();
                }
                res = waiting.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }

            assertResult(res, result);
            assertThat(identityOwners()).isEqualTo(otherCommits ? List.of(other.account())
                    : result.equals("linked") ? List.of(member.account()) : List.of());
        }

        static Stream<Arguments> insertWaits() {
            return Stream.of(
                    Arguments.of(true, false, "linkConflict"),
                    Arguments.of(false, false, "linked"),
                    Arguments.of(true, true, "restartRequired"),
                    Arguments.of(false, true, "restartRequired"));
        }
    }

    private record Member(UUID account, UUID session, String token) {
    }

    private record Attempt(String state, String cookie) {
    }

    private interface WhileWaiting {
        void run(HeldLock held) throws SQLException;
    }

    private interface Request {
        HttpResponse<String> send() throws Exception;
    }

    /** sql로 잠근 동안 request를 보내고, 그 요청이 기다리는 것을 확인한 뒤 change를 실행한다. change가 커밋한다. */
    private HttpResponse<String> whileHeld(String sql, UUID id, Request request, WhileWaiting change) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (HeldLock held = HeldLock.on(sql, id)) {
            Future<HttpResponse<String>> waiting = pool.submit(request::send);
            held.awaitWaiters(1);
            change.run(held);
            return waiting.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private void revoke(HeldLock held, Member member) throws SQLException {
        held.execute("UPDATE member_sessions SET revoked_at = now(), revoke_reason = 'LOGOUT' WHERE id = ?", member.session());
    }

    private Member member(String name) {
        UUID account = UUID.randomUUID();
        UUID profile = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                account, name + "@example.com", ts(NOW), ts(NOW), ts(NOW));
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', true, ?, 'PUBLIC', ?, ?)", profile, account, name, ts(NOW), ts(NOW));
        jdbc.update("INSERT INTO member_sessions (id, account_id, created_at, last_seen_at, idle_expires_at, absolute_expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)", session, account, ts(NOW), ts(NOW), ts(NOW.plus(Duration.ofDays(7))),
                ts(NOW.plus(Duration.ofDays(30))));
        String token = issuer.issue(account, session, profile, 1, NOW, NOW.plus(Duration.ofDays(1))).value();
        return new Member(account, session, "Bearer " + token);
    }

    private void expireAt(Member member, Instant at) {
        jdbc.update("UPDATE member_sessions SET idle_expires_at = ? WHERE id = ?", ts(at), member.session());
    }

    private void withdraw(Member member) {
        jdbc.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = ?, purge_after = ? WHERE id = ?",
                ts(NOW), ts(NOW.plus(Duration.ofDays(30))), member.account());
    }

    private void identity(Member member, String subject) {
        jdbc.update(INSERT_IDENTITY, member.account(), subject);
    }

    private List<Map<String, Object>> identities() {
        return jdbc.queryForList("SELECT * FROM oauth_identities ORDER BY id");
    }

    private List<UUID> identityOwners() {
        return jdbc.queryForList("SELECT account_id FROM oauth_identities", UUID.class);
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private HttpResponse<String> post(String authorization, String provider, String body, String contentType, String origin)
            throws Exception {
        HttpRequest.Builder request = request(provider + "/link")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        if (origin != null) {
            request.header("Origin", origin);
        }
        return send(request.build());
    }

    private HttpResponse<String> link(Member member, String provider, String body) throws Exception {
        return post(member.token(), provider, body, body == null ? null : "application/json", ORIGIN);
    }

    private void assertRejected(HttpResponse<String> res, int status, String code) {
        assertStartError(res, status, code);
        assertThat(count("member_oauth_requests")).isZero();
    }

    private Attempt begin(Member member, String returnPath) throws Exception {
        return attempt(link(member, "kakao", returnPath == null ? null : json.writeValueAsString(Map.of("returnPath", returnPath))), kakao);
    }

    private Attempt beginSignIn() throws Exception {
        return attempt(start("kakao", null), kakao);
    }

    private Attempt attempt(HttpResponse<String> res, FakeClient client) {
        assertThat(res.statusCode()).isEqualTo(200);
        return new Attempt(client.started.state(), cookies(res).get(OAUTH).value());
    }

    private HttpResponse<String> callback(Attempt attempt, String query) throws Exception {
        return send(request("kakao/callback?state=" + attempt.state() + "&" + query)
                .header("Cookie", OAUTH + "=" + attempt.cookie()).build());
    }

    private static String location(HttpResponse<String> res) {
        return res.headers().firstValue("Location").orElseThrow();
    }

    /**
     * 303과 Location, 그리고 결과가 signedIn이 아닌 콜백의 쿠키는 확인 쿠키 삭제 하나뿐인지 본다. 인증 시도는 소비돼 있다.
     *
     * @param result result 값. 뒤에 returnPath 쿼리를 이어 쓸 수 있다
     */
    private void assertResult(HttpResponse<String> res, String result) {
        assertThat(res.statusCode()).isEqualTo(303);
        assertThat(location(res)).isEqualTo(RESULT_PAGE + result);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(cookies(res)).containsOnlyKeys(OAUTH);
        assertThat(cookies(res).get(OAUTH).value()).isEmpty();
        assertThat(cookies(res).get(OAUTH).attributes())
                .containsExactlyInAnyOrder("Path=/api/v1", "Max-Age=0", "Secure", "HttpOnly", "SameSite=Lax");
        assertThat(count("member_oauth_requests")).isZero();
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        for (String table : List.of("member_oauth_requests", "member_refresh_tokens", "member_sessions", "oauth_identities",
                "profiles", "profile_username_reservations", "accounts")) {
            jdbc.update("DELETE FROM " + table);
        }
    }
}
