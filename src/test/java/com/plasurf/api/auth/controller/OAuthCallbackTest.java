package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.infra.mail.InMemoryEmailCodeSender;
import com.plasurf.api.infra.oauth.OAuthClient;
import com.plasurf.api.infra.oauth.OAuthIdentification;
import com.plasurf.api.support.ConsentDocumentFixtures;
import com.plasurf.api.support.FakeOAuthProviders;
import com.plasurf.api.support.FakeOAuthProviders.FakeClient;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.OAuthApiTest;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * 소셜 인증 콜백. 공급자는 가짜다(support/FakeOAuthProviders).
 * 기준: plasurf-docs design/api/authentication.md "소셜 인증 결과 처리"(결과 표, 콜백 처리 규칙),
 *       design/authentication.md "소셜 로그인과 연동", "탈퇴 복구 인증",
 *       design/api/openapi/member/authentication.yaml completeOAuthFlow, infrastructure/deployment.md "쿠키와 요청 출처 검증"
 */
@DisplayName("소셜 로그인 콜백 API")
class OAuthCallbackTest extends OAuthApiTest {

    private static final String SUBJECT = FakeOAuthProviders.SUBJECT;
    private static final Instant NOW = FixedTestClock.NOW;
    private static final String RESULT_PAGE = "https://plasurf.com/auth/oauth/result?provider=";

    @Autowired
    InMemoryEmailCodeSender mail;

    @BeforeEach
    void setUp() {
        clear();
        mail.clear();
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Nested
    @DisplayName("결과 주소와 콜백 요청")
    class CallbackRequest {

        static Stream<String> allowedPaths() {
            return Stream.of("/", "/places/1?tab=review&sort=new#top", "/검색/서핑 스팟", "/a//b", "/" + "a".repeat(2045),
                    "/" + "가".repeat(227), "/" + "\uD83C\uDFC4".repeat(170));
        }

        @ParameterizedTest
        @MethodSource("allowedPaths")
        @DisplayName("내부 경로는 저장하고 결과 Location에 인코딩해 붙여 다른 쿼리 값을 덮어쓰지 못한다")
        void acceptsInternalPath(String path) throws Exception {
            Attempt attempt = begin("kakao", path);

            HttpResponse<String> res = callback("kakao", attempt, "code=c1");

            String location = res.headers().firstValue("Location").orElseThrow();
            String encoded = location.substring((RESULT_PAGE + "kakao&result=signupRequired&returnPath=").length());
            assertThat(location).startsWith(RESULT_PAGE + "kakao&result=signupRequired&returnPath=");
            assertThat(encoded).doesNotContain("&", "#", "=", "?", "/");
            assertThat(java.net.URLDecoder.decode(encoded, StandardCharsets.UTF_8)).isEqualTo(path);
        }

        @ParameterizedTest
        @ValueSource(strings = {"twitter", "KAKAO"})
        @DisplayName("모르는 provider의 콜백은 303이 아니라 400이다")
        void unknownProvider(String provider) throws Exception {
            assertStartError(send(request(provider + "/callback?state=a").header("Cookie", OAUTH + "=b").build()),
                    400, "VALIDATION_FAILED");
        }

        @Test
        @DisplayName("DB 연결을 얻지 못하면 콜백은 소비하지 않은 failed다")
        void noConnection(CapturedOutput output) throws Exception {
            Attempt attempt = begin("kakao", null);
            LogCheck log = LogCheck.fromNow(output);

            withPool(dataSource.getMaximumPoolSize(), () -> assertResult(callback("kakao", attempt, "code=c1"), "kakao", "failed"));

            log.hasLine("ERROR", "DB 오류로 OAuth 요청을 중단했다", "stage=consume");
            assertThat(count("member_oauth_requests")).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("소비 전 판정")
    class BeforeConsume {

        /** {s}는 시작한 state, {c}는 확인 쿠키 값이다. */
        static Stream<Arguments> mismatches() {
            return Stream.of(
                    Arguments.of("state 없음", "kakao", "code=c1", "{c}"),
                    Arguments.of("state 빔", "kakao", "state=&code=c1", "{c}"),
                    Arguments.of("state 두 번", "kakao", "state={s}&state={s}&code=c1", "{c}"),
                    Arguments.of("모르는 state", "kakao", "state=other&code=c1", "{c}"),
                    Arguments.of("쿠키 없음", "kakao", "state={s}&code=c1", null),
                    Arguments.of("다른 브라우저 쿠키", "kakao", "state={s}&code=c1", "other-browser"),
                    Arguments.of("다른 공급자 경로", "google", "state={s}&code=c1", "{c}"));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("mismatches")
        @DisplayName("맞지 않으면 restartRequired이고 쿠키를 건드리지 않으며 시도가 남는다")
        void restartRequired(String name, String provider, String query, String cookie) throws Exception {
            Attempt attempt = begin("kakao", "/a");

            HttpResponse<String> res = get(provider, query.replace("{s}", attempt.state()),
                    cookie == null ? null : cookie.replace("{c}", attempt.cookie()));

            assertResult(res, provider, "restartRequired");
            assertThat(cookies(res)).isEmpty();
            assertThat(count("member_oauth_requests")).isEqualTo(1);
            assertThat(kakao.exchanges).isEmpty();
            assertThat(google.exchanges).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(longs = {0, 1})
        @DisplayName("만료 시각과 같거나 지났으면 restartRequired다")
        void expired(long secondsAfter) throws Exception {
            Attempt attempt = begin("kakao", null);
            clock.set(NOW.plus(Duration.ofMinutes(10)).plusSeconds(secondsAfter));

            HttpResponse<String> res = callback("kakao", attempt, "code=c1");

            assertResult(res, "kakao", "restartRequired");
            assertThat(cookies(res)).isEmpty();
            assertThat(count("member_oauth_requests")).isEqualTo(1);
        }

        @Test
        @DisplayName("만료 직전에는 소비한다")
        void justBeforeExpiry() throws Exception {
            Attempt attempt = begin("kakao", null);
            clock.set(NOW.plus(Duration.ofMinutes(10)).minusMillis(1));

            assertResult(callback("kakao", attempt, "code=c1"), "kakao", "signupRequired");
        }

        @Test
        @DisplayName("소비 중 DB 오류는 failed이고 쿠키를 건드리지 않는다")
        void consumeFails(CapturedOutput output) throws Exception {
            Attempt attempt = begin("kakao", null);
            LogCheck log = LogCheck.fromNow(output);

            withoutPrivilege("DELETE", "member_oauth_requests", () -> {
                HttpResponse<String> res = callback("kakao", attempt, "code=c1");
                assertResult(res, "kakao", "failed");
                assertThat(cookies(res)).isEmpty();
            });

            log.hasLine("ERROR", "DB 오류로 OAuth 요청을 중단했다", "stage=consume");
            assertThat(kakao.exchanges).isEmpty();
        }

        @Test
        @DisplayName("다시 시작하면 앞에 시작한 창은 restartRequired고 뒤의 창은 계속된다")
        void latestWindowWins() throws Exception {
            Attempt first = begin("kakao", null);
            Attempt second = begin("kakao", null);

            assertResult(get("kakao", "state=" + first.state() + "&code=c1", second.cookie()), "kakao", "restartRequired");
            assertResult(callback("kakao", second, "code=c1"), "kakao", "signupRequired");
        }
    }

    @Nested
    @DisplayName("소비 뒤 판정")
    class AfterConsume {

        static Stream<Arguments> failures() {
            return Stream.of(
                    Arguments.of("error=access_denied", "cancelled"),
                    Arguments.of("error=access_denied&code=c1", "cancelled"),
                    Arguments.of("error=temporarily_unavailable", "providerUnavailable"),
                    Arguments.of("error=server_error", "providerUnavailable"),
                    Arguments.of("error=invalid_scope&code=c1", "failed"),
                    Arguments.of("error=&code=c1", "failed"),
                    Arguments.of("error=access_denied&error=access_denied", "failed"),
                    Arguments.of("", "failed"),
                    Arguments.of("code=", "failed"),
                    Arguments.of("code=c1&code=c2", "failed"));
        }

        @ParameterizedTest(name = "{0} -> {1}")
        @MethodSource("failures")
        @DisplayName("error를 code보다 먼저 보고 공급자를 부르지 않으며 확인 쿠키만 지운다")
        void providerResponse(String query, String result) throws Exception {
            Attempt attempt = begin("kakao", "/a");

            HttpResponse<String> res = callback("kakao", attempt, query);

            assertStopped(res, result);
            assertThat(kakao.exchanges).isEmpty();
        }

        static Stream<Arguments> identifications() {
            Function<OAuthClient.CodeExchange, OAuthIdentification> broken = exchange -> {
                throw new IllegalStateException("code=" + exchange.code());
            };
            return Stream.of(
                    Arguments.of("일시 장애", (Function<OAuthClient.CodeExchange, OAuthIdentification>)
                            exchange -> new OAuthIdentification.Unavailable(), "providerUnavailable"),
                    Arguments.of("거절", (Function<OAuthClient.CodeExchange, OAuthIdentification>)
                            exchange -> new OAuthIdentification.Rejected(), "failed"),
                    Arguments.of("예상하지 못한 예외", broken, "failed"));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("identifications")
        @DisplayName("공급자 확인 실패는 결과로 바꾸고 확인 쿠키만 지운다. 예외 메시지는 로그에 없다")
        void identificationFails(String name, Function<OAuthClient.CodeExchange, OAuthIdentification> behavior, String result,
                CapturedOutput output) throws Exception {
            Attempt attempt = begin("kakao", "/a");
            kakao.behavior = behavior;
            LogCheck log = LogCheck.fromNow(output);

            assertStopped(callback("kakao", attempt, "code=secret-code-51"), result);

            log.lacks("인증 코드", "secret-code-51").lacks("state", attempt.state());
        }

        @Test
        @DisplayName("공급자에는 저장한 PKCE 검증값, nonce 해시, 같은 콜백 주소를 넘긴다")
        void passesStoredValues() throws Exception {
            Attempt attempt = begin("kakao", null);
            Map<String, Object> row = jdbc.queryForMap("SELECT * FROM member_oauth_requests");

            callback("kakao", attempt, "code=c1");

            OAuthClient.CodeExchange exchange = kakao.exchanges.getFirst();
            assertThat(exchange.code()).isEqualTo("c1");
            assertThat(exchange.state()).isEqualTo(attempt.state());
            assertThat(exchange.redirectUri()).isEqualTo("https://api.plasurf.com/api/v1/auth/oauth/kakao/callback");
            assertThat(exchange.codeVerifier()).isEqualTo(row.get("pkce_verifier"));
            assertThat(exchange.nonceHash()).isEqualTo((byte[]) row.get("oidc_nonce_hash"));
        }

        @Test
        @DisplayName("LINK 시도는 로그인으로 처리하지 않는다")
        void linkIsNotSignIn() throws Exception {
            insertLinkedMember("ACTIVE", null);
            assertResult(callback("kakao", begin("kakao", null), "code=c1"), "kakao", "signedIn");
            Attempt attempt = begin("kakao", null);
            jdbc.update("UPDATE member_oauth_requests SET purpose = 'LINK', member_session_id = (SELECT id FROM member_sessions)");

            assertStopped(callback("kakao", attempt, "code=c1"), "failed");

            assertThat(count("member_sessions")).isEqualTo(1);
            assertThat(kakao.exchanges).hasSize(1);
        }

        @ParameterizedTest
        @ValueSource(strings = {"oauth_identities", "member_sessions"})
        @DisplayName("식별자를 확인한 뒤의 DB 오류는 failed다")
        void signInFails(String table, CapturedOutput output) throws Exception {
            insertLinkedMember("ACTIVE", null);
            Attempt attempt = begin("kakao", "/a");
            LogCheck log = LogCheck.fromNow(output);

            withoutPrivilege(table.equals("oauth_identities") ? "SELECT" : "INSERT", table,
                    () -> assertStopped(callback("kakao", attempt, "code=c1"), "failed"));

            log.hasLine("ERROR", "DB 오류로 OAuth 요청을 중단했다", "stage=signIn");
        }

        @Test
        @DisplayName("같은 콜백이 동시에 두 번 오면 하나만 소비하고 공급자도 한 번 부른다")
        void consumesOnce() throws Exception {
            Attempt attempt = begin("kakao", null);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            List<String> locations = new ArrayList<>();
            try (HeldLock held = HeldLock.on("SELECT 1 FROM member_oauth_requests FOR UPDATE")) {
                List<Future<HttpResponse<String>>> sent = List.of(pool.submit(() -> callback("kakao", attempt, "code=c1")),
                        pool.submit(() -> callback("kakao", attempt, "code=c1")));
                held.awaitWaiters(2);
                held.commit();
                for (Future<HttpResponse<String>> response : sent) {
                    locations.add(response.get(30, TimeUnit.SECONDS).headers().firstValue("Location").orElseThrow());
                }
            } finally {
                pool.shutdownNow();
            }

            assertThat(locations).containsExactlyInAnyOrder(
                    RESULT_PAGE + "kakao&result=signupRequired", RESULT_PAGE + "kakao&result=restartRequired");
            assertThat(kakao.exchanges).hasSize(1);
        }

        @Test
        @DisplayName("공급자를 기다리는 동안 DB 연결을 쥐지 않고 소비는 이미 커밋돼 있다(남은 연결 1개)")
        void releasesConnectionWhileCallingProvider() throws Exception {
            Attempt attempt = begin("kakao", null);
            AtomicBoolean committed = new AtomicBoolean();
            kakao.behavior = exchange -> {
                try (Connection connection = dataSource.getConnection();
                        var rs = connection.createStatement().executeQuery("SELECT count(*) FROM member_oauth_requests")) {
                    rs.next();
                    committed.set(rs.getInt(1) == 0);
                } catch (SQLException e) {
                    throw new IllegalStateException("남은 연결을 얻지 못했다", e);
                }
                return new OAuthIdentification.Identified(SUBJECT);
            };

            withPool(dataSource.getMaximumPoolSize() - 1,
                    () -> assertResult(callback("kakao", attempt, "code=c1"), "kakao", "signupRequired"));

            assertThat(committed).isTrue();
        }
    }

    @Nested
    @DisplayName("로그인 처리")
    class SignIn {

        @Test
        @DisplayName("연결된 활성 계정은 signedIn, 갱신 쿠키와 확인 쿠키 삭제. 로그인 실패 집계는 그대로다")
        void signedIn() throws Exception {
            insertLinkedMember("ACTIVE", null);
            jdbc.update("INSERT INTO login_throttles (realm, scope_type, scope_key, window_started_at, failure_count, last_failed_at, "
                    + "expires_at) VALUES ('MEMBER', 'SOURCE', '\\x01', ?, 3, ?, ?)", ts(NOW), ts(NOW), ts(NOW.plusSeconds(3600)));

            HttpResponse<String> res = callback("kakao", begin("kakao", "/me"), "code=c1");

            assertResult(res, "kakao", "signedIn&returnPath=%2Fme");
            assertThat(cookies(res)).containsOnlyKeys(OAUTH, "plasurf_refresh");
            assertDeleted(res);
            assertThat(cookies(res).get("plasurf_refresh").attributes())
                    .containsExactlyInAnyOrder("Path=/api/v1", "Max-Age=604800", "Secure", "HttpOnly", "SameSite=Lax");
            assertThat(jdbc.queryForObject("SELECT token_hash FROM member_refresh_tokens", byte[].class))
                    .isEqualTo(RandomToken.hashOf(cookies(res).get("plasurf_refresh").value()));
            assertThat(jdbc.queryForObject("SELECT failure_count FROM login_throttles", Integer.class)).isEqualTo(3);
            assertThat(count("member_oauth_requests")).isZero();
        }

        @Test
        @DisplayName("복구 기한이 남은 탈퇴 예약 계정은 withdrawalPending, 복구 쿠키만 발급하고 returnPath는 없다")
        void withdrawalPending() throws Exception {
            insertLinkedMember("WITHDRAWAL_PENDING", NOW.plusSeconds(60));

            HttpResponse<String> res = callback("kakao", begin("kakao", "/me"), "code=c1");

            assertResult(res, "kakao", "withdrawalPending");
            assertThat(cookies(res)).containsOnlyKeys(OAUTH, "plasurf_withdrawal_recovery");
            assertDeleted(res);
            assertThat(cookies(res).get("plasurf_withdrawal_recovery").attributes())
                    .containsExactlyInAnyOrder("Path=/api/v1/auth/withdrawal-recovery", "Max-Age=60", "Secure", "HttpOnly", "SameSite=Lax");
            assertThat(count("member_sessions")).isZero();
        }

        @ParameterizedTest
        @ValueSource(strings = {"WITHDRAWAL_PENDING", "PURGING"})
        @DisplayName("복구 마감이 됐거나 파기 중인 계정은 accountUnavailable이다")
        void accountUnavailable(String status) throws Exception {
            insertLinkedMember(status, NOW);

            assertStopped(callback("kakao", begin("kakao", "/me"), "code=c1"), "accountUnavailable");

            assertThat(count("member_sessions")).isZero();
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        @DisplayName("계정이 잠겨 있으면 기다렸다가 그때의 시각과 상태로 판정한다")
        void waitsForAccountLock(boolean deadlinePasses) throws Exception {
            UUID account = insertLinkedMember("ACTIVE", null);
            Attempt attempt = begin("kakao", null);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            HttpResponse<String> res;
            try (HeldLock held = HeldLock.on("SELECT 1 FROM accounts WHERE id = ? FOR UPDATE", account)) {
                Future<HttpResponse<String>> waiting = pool.submit(() -> callback("kakao", attempt, "code=c1"));
                held.awaitWaiters(1);
                held.execute("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = ?, purge_after = ?, "
                        + "auth_version = 2 WHERE id = ?", ts(NOW), ts(NOW.plusSeconds(60)), account);
                if (deadlinePasses) {
                    clock.set(NOW.plusSeconds(60));
                }
                held.commit();
                res = waiting.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }

            assertResult(res, "kakao", deadlinePasses ? "accountUnavailable" : "withdrawalPending");
            assertThat(count("member_sessions")).isZero();
        }

        @Test
        @DisplayName("연결이 없으면 signupRequired, 이메일 확인과 가입 완료를 거쳐 다시 로그인하면 signedIn이다")
        void signupThenSignIn() throws Exception {
            ConsentDocumentFixtures.insertRequired(owner, NOW.minusSeconds(60));

            HttpResponse<String> res = callback("kakao", begin("kakao", "/me"), "code=c1");

            assertResult(res, "kakao", "signupRequired&returnPath=%2Fme");
            assertThat(cookies(res)).containsOnlyKeys(OAUTH, "plasurf_signup");
            assertDeleted(res);
            assertThat(cookies(res).get("plasurf_signup").attributes())
                    .containsExactlyInAnyOrder("Path=/api/v1", "Max-Age=1800", "Secure", "HttpOnly", "SameSite=Lax");
            assertThat(jdbc.queryForMap("SELECT provider, provider_subject FROM signup_sessions"))
                    .containsEntry("provider", "kakao").containsEntry("provider_subject", SUBJECT);
            assertThat(count("accounts")).isZero();

            String signup = cookies(res).get("plasurf_signup").value();
            JsonNode challenge = json.readTree(signup(signup, "email-challenges", "{\"email\":\"surfer@example.com\"}").body());
            assertThat(signup(signup, "email-verifications", json.writeValueAsString(Map.of(
                    "challengeId", challenge.get("challengeId").asString(), "code", mail.sent().getLast().code()))).statusCode())
                    .isEqualTo(200);
            String consents = json.writeValueAsString(ConsentDocumentFixtures.REQUIRED_CODES.stream()
                    .map(code -> Map.of("code", code, "version", ConsentDocumentFixtures.VERSION)).toList());
            assertThat(signup(signup, "complete", "{\"username\":\"surfer\",\"consents\":" + consents + "}").statusCode())
                    .isEqualTo(201);

            assertResult(callback("kakao", begin("kakao", null), "code=c2"), "kakao", "signedIn");
        }

        @Test
        @DisplayName("state, 코드, 외부 식별자, 쿠키 값, 오류 설명, returnPath는 로그에 없다")
        void logsNoSecrets(CapturedOutput output) throws Exception {
            insertLinkedMember("ACTIVE", null);
            LogCheck log = LogCheck.fromNow(output);
            Attempt first = begin("kakao", "/private-path-77");
            HttpResponse<String> signedIn = callback("kakao", first, "code=secret-code-51");
            Attempt second = begin("kakao", null);
            callback("kakao", second, "error=server_error&error_description=secret-description-13");

            log.lacks("state", first.state()).lacks("state", second.state()).lacks("인증 코드", "secret-code-51")
                    .lacks("외부 식별자", SUBJECT).lacks("확인 쿠키", first.cookie())
                    .lacks("갱신 토큰", cookies(signedIn).get("plasurf_refresh").value())
                    .lacks("오류 설명", "secret-description-13").lacks("복귀 경로", "private-path-77");
        }
    }

    /** 시작한 인증 시도. 콜백에 돌려줄 state와 확인용 쿠키 값 */
    private record Attempt(String state, String cookie) {
    }

    private void assertDeleted(HttpResponse<String> res) {
        assertThat(cookies(res).get(OAUTH).value()).isEmpty();
        assertThat(cookies(res).get(OAUTH).attributes())
                .containsExactlyInAnyOrder("Path=/api/v1", "Max-Age=0", "Secure", "HttpOnly", "SameSite=Lax");
    }

    /** @param result result 값. 뒤에 returnPath 쿼리를 이어 쓸 수 있다 */
    private void assertResult(HttpResponse<String> res, String provider, String result) {
        assertThat(res.statusCode()).isEqualTo(303);
        assertThat(res.headers().firstValue("Location")).contains(RESULT_PAGE + provider + "&result=" + result);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
    }

    /** 소비한 뒤 인증을 끝내지 못한 결과. returnPath가 없고 확인 쿠키만 지운다. */
    private void assertStopped(HttpResponse<String> res, String result) {
        assertResult(res, "kakao", result);
        assertThat(cookies(res)).containsOnlyKeys(OAUTH);
        assertDeleted(res);
        assertThat(count("member_oauth_requests")).isZero();
        assertThat(count("signup_sessions")).isZero();
    }

    private Attempt begin(String provider, String returnPath) throws Exception {
        HttpResponse<String> res = start(provider,
                returnPath == null ? null : json.writeValueAsString(Map.of("returnPath", returnPath)));
        assertThat(res.statusCode()).isEqualTo(200);
        FakeClient client = provider.equals("kakao") ? kakao : google;
        return new Attempt(client.started.state(), cookies(res).get(OAUTH).value());
    }

    private HttpResponse<String> get(String provider, String query, String cookie) throws Exception {
        HttpRequest.Builder request = request(provider + "/callback?" + query);
        if (cookie != null) {
            request.header("Cookie", OAUTH + "=" + cookie);
        }
        return send(request.build());
    }

    private HttpResponse<String> callback(String provider, Attempt attempt, String query) throws Exception {
        return get(provider, "state=" + URLEncoder.encode(attempt.state(), StandardCharsets.UTF_8) + "&" + query, attempt.cookie());
    }

    private HttpResponse<String> signup(String cookie, String step, String body) throws Exception {
        return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/signup-sessions/current/" + step))
                .header("Content-Type", "application/json").header("Origin", ORIGIN).header("Cookie", "plasurf_signup=" + cookie)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private UUID insertLinkedMember(String status, Instant purgeAfter) {
        UUID account = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, withdrawal_requested_at, purge_after, created_at, "
                        + "updated_at) VALUES (?, 'member@example.com', ?, ?, ?, ?, ?, ?)",
                account, ts(NOW), status, purgeAfter == null ? null : ts(NOW), purgeAfter == null ? null : ts(purgeAfter),
                ts(NOW), ts(NOW));
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', true, 'member', 'PUBLIC', ?, ?)", UUID.randomUUID(), account, ts(NOW), ts(NOW));
        jdbc.update("INSERT INTO oauth_identities (id, account_id, provider, provider_subject, linked_at) VALUES (?, ?, 'kakao', ?, ?)",
                UUID.randomUUID(), account, SUBJECT, ts(NOW));
        return account;
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        for (String table : List.of("member_oauth_requests", "member_refresh_tokens", "member_sessions", "password_credentials",
                "oauth_identities", "account_consents", "profiles", "profile_username_reservations", "accounts",
                "email_verifications", "signup_sessions", "login_throttles")) {
            jdbc.update("DELETE FROM " + table);
        }
        owner.update("DELETE FROM consent_document_versions");
    }
}
