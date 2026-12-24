package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.infra.mail.InMemoryEmailCodeSender;
import com.plasurf.api.support.ConsentDocumentFixtures;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.nio.ByteBuffer;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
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
 * 가입 인증 코드 확인과, 확인 결과가 가입 진행 상태 조회에 보이는지를 실제 서버와 DB로 확인한다.
 * 기준: plasurf-docs design/api/openapi/member/signup.yaml verifySignupCode, getSignupStatus,
 *       design/api/authentication.md "가입 인증 코드 확인", "가입 진행 상태 조회", "코드와 링크의 사용 범위",
 *       design/authentication.md "회원 가입과 동의", "이메일 확인과 발송" 5, design/api/README.md "이메일 코드 오류"
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "plasurf.allowed-origins=" + SignupEmailVerificationTest.ORIGIN)
@Import({PostgresTestDatabase.class, SignupEmailVerificationTest.TestBeans.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("가입 인증 코드 확인")
class SignupEmailVerificationTest {

    static final String ORIGIN = "http://web.test";
    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String SESSIONS = "/api/v1/signup-sessions";
    private static final String VERIFICATIONS = SESSIONS + "/current/email-verifications";
    private static final String EMAIL = "surfer@example.com";
    private static final String CODE = "012345";
    private static final String WRONG = "999999";

    @Value("${local.server.port}")
    int port;

    @Value("${plasurf.email-code-hmac-key}")
    String hmacKey;

    @Autowired
    JdbcTemplate jdbc;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();

    @Autowired
    MovableClock clock;

    @Autowired
    InMemoryEmailCodeSender sender;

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

    /** NOW에 멈춰 있다가 테스트가 옮길 수 있는 시계. */
    static class MovableClock extends Clock {
        volatile Instant now = NOW;

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    @BeforeEach
    void clearBefore() {
        clear();
        // 가입 진행 상태 조회는 필수 동의 문서가 모두 적용 중이어야 200이다.
        ConsentDocumentFixtures.insertRequired(owner, NOW.minus(Duration.ofDays(1)));
    }

    @AfterEach
    void clearAfter() {
        clear();
    }

    @Test
    @DisplayName("맞는 코드면 200과 이메일, emailVerified true, 캐시 금지를 응답하고 verified_at을 남긴다")
    void verifies(CapturedOutput output) throws Exception {
        String token = insertSession();
        UUID id = insertIssued(token, EMAIL, CODE);
        LogCheck logs = LogCheck.fromNow(output);

        HttpResponse<String> res = verify(token, id, CODE);

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        JsonNode body = json.readTree(res.body());
        assertThat(body.get("email").asString()).isEqualTo(EMAIL);
        assertThat(body.get("emailVerified").asBoolean()).isTrue();
        Map<String, Object> row = row(id);
        assertThat(((Timestamp) row.get("verified_at")).toInstant()).isEqualTo(NOW);
        assertThat(row.get("failed_attempts")).isEqualTo(0);
        assertThat(row.get("invalidated_at")).isNull();
        // 로그에 코드와 이메일 원문이 없다 (docs/code-guide.md "9. 로그").
        logs.lacksCode("코드", CODE).lacksIgnoringCase("이메일", EMAIL);
    }

    @Test
    @DisplayName("틀린 코드면 400 EMAIL_CODE_INVALID이고 failed_attempts가 하나 는다")
    void wrongCode() throws Exception {
        String token = insertSession();
        UUID id = insertIssued(token, EMAIL, CODE);

        HttpResponse<String> res = verify(token, id, WRONG);

        assertThat(res.statusCode()).isEqualTo(400);
        assertThat(code(res)).isEqualTo("EMAIL_CODE_INVALID");
        assertThat(res.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(row(id).get("failed_attempts")).isEqualTo(1);
        assertThat(row(id).get("verified_at")).isNull();
    }

    /**
     * 기준: "코드와 링크의 사용 범위" (최대 10회 입력), README "이메일 코드 오류" (입력 횟수를 소진하면 409).
     * 10번째 틀림은 더 입력할 수 없으므로 409다(총괄 결정, 2026-12-10).
     */
    @Test
    @DisplayName("9번째 틀림까지 400, 10번째 틀림은 409이고 그 뒤에는 맞는 코드도 409다")
    void exhaustsAttempts() throws Exception {
        String token = insertSession();
        UUID id = insertIssued(token, EMAIL, CODE);
        jdbc.update("UPDATE email_verifications SET failed_attempts = 8 WHERE id = ?", id);

        HttpResponse<String> ninth = verify(token, id, WRONG);
        HttpResponse<String> tenth = verify(token, id, WRONG);
        HttpResponse<String> correct = verify(token, id, CODE);

        assertThat(ninth.statusCode()).isEqualTo(400);
        assertThat(code(tenth)).isEqualTo("EMAIL_CHALLENGE_UNAVAILABLE");
        assertThat(tenth.statusCode()).isEqualTo(409);
        assertThat(correct.statusCode()).isEqualTo(409);
        assertThat(code(correct)).isEqualTo("EMAIL_CHALLENGE_UNAVAILABLE");
        assertThat(row(id).get("failed_attempts")).isEqualTo(10);
        assertThat(row(id).get("verified_at")).isNull();
        JsonNode status = status(token);
        assertThat(status.get("challenge").isNull()).isTrue();
        assertThat(status.get("email").isNull()).isTrue();
    }

    @Nested
    @DisplayName("새 코드가 필요한 경우 409 EMAIL_CHALLENGE_UNAVAILABLE이고 failed_attempts는 그대로다")
    class Unavailable {

        @Test
        @DisplayName("만료 시각 정각")
        void expired() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, CODE);
            clock.now = NOW.plus(Duration.ofMinutes(10));

            assertUnavailable(token, id, WRONG);
        }

        @Test
        @DisplayName("무효화된 코드")
        void invalidated() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, CODE);
            jdbc.update("UPDATE email_verifications SET invalidated_at = ? WHERE id = ?", Timestamp.from(NOW), id);

            assertUnavailable(token, id, CODE);
        }

        @Test
        @DisplayName("이미 확인한 코드")
        void alreadyVerified() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, CODE);
            assertThat(verify(token, id, CODE).statusCode()).isEqualTo(200);

            assertUnavailable(token, id, CODE);
        }

        @Test
        @DisplayName("접수만 되고 활성화되지 않은 코드")
        void notActivated() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, CODE);
            jdbc.update("UPDATE email_verifications SET issued_at = NULL, expires_at = NULL WHERE id = ?", id);

            assertUnavailable(token, id, CODE);
        }

        @Test
        @DisplayName("다른 가입 세션의 코드")
        void otherSession() throws Exception {
            String owner = insertSession();
            UUID id = insertIssued(owner, EMAIL, CODE);

            assertUnavailable(insertSession(), id, CODE);
        }

        @Test
        @DisplayName("없는 challengeId")
        void unknown() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, CODE);

            HttpResponse<String> res = verify(token, UUID.randomUUID(), CODE);

            assertThat(res.statusCode()).isEqualTo(409);
            assertThat(code(res)).isEqualTo("EMAIL_CHALLENGE_UNAVAILABLE");
            assertThat(row(id).get("failed_attempts")).isEqualTo(0);
        }

        private void assertUnavailable(String token, UUID id, String code) throws Exception {
            Object attemptsBefore = row(id).get("failed_attempts");

            HttpResponse<String> res = verify(token, id, code);

            assertThat(res.statusCode()).isEqualTo(409);
            assertThat(code(res)).isEqualTo("EMAIL_CHALLENGE_UNAVAILABLE");
            assertThat(row(id).get("failed_attempts")).isEqualTo(attemptsBefore);
        }
    }

    /** 기준: "가입 인증 코드 확인" 중복 처리, design/authentication.md "회원 가입과 동의" (중복이면 코드를 무효화하고 세션을 유지) */
    @Test
    @DisplayName("코드는 맞지만 이메일이 이미 등록돼 있으면 409 SIGNUP_EMAIL_IN_USE, 코드를 무효화하고 다른 이메일로 다시 보낼 수 있다")
    void emailInUse() throws Exception {
        String token = insertSession();
        UUID id = insertIssued(token, EMAIL, CODE);
        jdbc.update("INSERT INTO accounts (id, email, status, created_at, updated_at) VALUES (uuidv7(), ?, 'ACTIVE', ?, ?)",
                EMAIL, Timestamp.from(NOW), Timestamp.from(NOW));

        HttpResponse<String> res = verify(token, id, CODE);

        assertThat(res.statusCode()).isEqualTo(409);
        assertThat(code(res)).isEqualTo("SIGNUP_EMAIL_IN_USE");
        assertThat(((Timestamp) row(id).get("invalidated_at")).toInstant()).isEqualTo(NOW);
        assertThat(row(id).get("verified_at")).isNull();
        JsonNode status = status(token);
        assertThat(status.get("emailVerified").asBoolean()).isFalse();
        assertThat(status.get("email").isNull()).isTrue();
        assertThat(sendChallenge(token, "other@example.com").statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("탈퇴로 이메일이 비워진 계정은 중복이 아니다")
    void withdrawnAccountIsNotInUse() throws Exception {
        String token = insertSession();
        UUID id = insertIssued(token, EMAIL, CODE);
        Timestamp past = Timestamp.from(NOW.minus(Duration.ofDays(40)));
        jdbc.update("INSERT INTO accounts (id, email, status, withdrawal_requested_at, purge_after, withdrawn_at, created_at, updated_at) "
                + "VALUES (uuidv7(), NULL, 'WITHDRAWN', ?, ?, ?, ?, ?)", past, past, past, past, past);

        assertThat(verify(token, id, CODE).statusCode()).isEqualTo(200);
    }

    /** 리뷰 대비: 행 잠금 없이 읽고 더하면 동시에 들어온 틀린 값이 모두 9 이하를 보고 400을 받는다. */
    @Test
    @DisplayName("같은 코드에 틀린 값 15개를 동시에 내도 failed_attempts는 10을 넘지 않고 400은 9개까지다")
    void concurrentWrongCodes() throws Exception {
        String token = insertSession();
        UUID id = insertIssued(token, EMAIL, CODE);
        ExecutorService pool = Executors.newFixedThreadPool(15);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();

        for (int i = 0; i < 15; i++) {
            futures.add(pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return verify(token, id, WRONG);
            }));
        }
        start.countDown();
        List<Integer> statuses = new ArrayList<>();
        for (Future<HttpResponse<String>> future : futures) {
            statuses.add(future.get(20, TimeUnit.SECONDS).statusCode());
        }
        pool.shutdown();

        assertThat(statuses).filteredOn(s -> s == 400).hasSize(9);
        assertThat(statuses).filteredOn(s -> s == 409).hasSize(6);
        assertThat(row(id).get("failed_attempts")).isEqualTo(10);
    }

    @Nested
    @DisplayName("요청 거절")
    class Rejected {

        @Test
        @DisplayName("가입 쿠키가 없으면 401 SIGNUP_SESSION_UNAVAILABLE")
        void noCookie() throws Exception {
            HttpResponse<String> res = http.send(post(null, Map.of("challengeId", UUID.randomUUID().toString(), "code", CODE))
                    .build(), HttpResponse.BodyHandlers.ofString());

            assertThat(res.statusCode()).isEqualTo(401);
            assertThat(code(res)).isEqualTo("SIGNUP_SESSION_UNAVAILABLE");
        }

        @Test
        @DisplayName("Origin이 허용 출처가 아니면 403이고 행을 바꾸지 않는다")
        void rejectsOrigin() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, CODE);

            HttpResponse<String> res = http.send(post(token, Map.of("challengeId", id.toString(), "code", CODE))
                    .setHeader("Origin", "http://evil.test").build(), HttpResponse.BodyHandlers.ofString());

            assertThat(res.statusCode()).isEqualTo(403);
            assertThat(row(id).get("verified_at")).isNull();
        }

        @Test
        @DisplayName("코드가 6자리 숫자가 아니면 400 VALIDATION_FAILED이고 failed_attempts는 그대로다")
        void invalidCode() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, CODE);

            for (String code : List.of("12345", "1234567", "12345a", "١٢٣٤٥٦")) {
                HttpResponse<String> res = verify(token, id, code);

                assertThat(res.statusCode()).as(code).isEqualTo(400);
                assertThat(code(res)).isEqualTo("VALIDATION_FAILED");
            }
            assertThat(row(id).get("failed_attempts")).isEqualTo(0);
        }

        /**
         * 기준: components.yaml EmailVerificationRequest (code는 type: string). 숫자로 보내면 앞자리 0이 사라진 값을 확인하게 된다.
         * PR #25 리뷰: 고치기 전에는 숫자 123456이 문자열로 바뀌어 통과했다.
         */
        @Test
        @DisplayName("code를 JSON 숫자로 보내면 400 VALIDATION_FAILED이고 failed_attempts는 그대로다")
        void numericCode() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, "123456");

            HttpResponse<String> res = http.send(HttpRequest.newBuilder(uri(VERIFICATIONS))
                            .header("Origin", ORIGIN)
                            .header("Content-Type", "application/json")
                            .header("Cookie", SignupSessionController.COOKIE_NAME + "=" + token)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"challengeId\":\"" + id + "\",\"code\":123456}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertThat(res.statusCode()).isEqualTo(400);
            assertThat(code(res)).isEqualTo("VALIDATION_FAILED");
            assertThat(row(id).get("verified_at")).isNull();
            assertThat(row(id).get("failed_attempts")).isEqualTo(0);
        }

        /**
         * 기준: components.yaml EmailVerificationRequest (challengeId는 type: string, format: uuid).
         * PR #25 리뷰: 고치기 전에는 Jackson UUIDDeserializer가 24자 Base64, 22자 URL용 Base64를 UUID로 풀어 맞는 코드면 확인까지 통과했다.
         */
        @Test
        @DisplayName("challengeId를 Base64, URL용 Base64, 숫자로 보내면 400 VALIDATION_FAILED이고 failed_attempts는 그대로다")
        void nonCanonicalChallengeId() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, CODE);
            byte[] bytes = ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
            String base64 = Base64.getEncoder().encodeToString(bytes);
            String urlBase64 = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            assertThat(base64).hasSize(24);
            assertThat(urlBase64).hasSize(22);

            for (String challengeId : List.of("\"" + base64 + "\"", "\"" + urlBase64 + "\"", "123456")) {
                HttpResponse<String> res = verifyRaw(token, "{\"challengeId\":" + challengeId + ",\"code\":\"" + CODE + "\"}");

                assertThat(res.statusCode()).as(challengeId).isEqualTo(400);
                assertThat(code(res)).isEqualTo("VALIDATION_FAILED");
            }
            assertThat(row(id).get("verified_at")).isNull();
            assertThat(row(id).get("failed_attempts")).isEqualTo(0);
        }

        @Test
        @DisplayName("대문자 16진수 UUID는 그대로 받는다")
        void upperCaseChallengeId() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, CODE);

            HttpResponse<String> res = verifyRaw(token,
                    "{\"challengeId\":\"" + id.toString().toUpperCase(Locale.ROOT) + "\",\"code\":\"" + CODE + "\"}");

            assertThat(res.statusCode()).isEqualTo(200);
        }

        @Test
        @DisplayName("challengeId가 UUID가 아니거나 빠지면 400 VALIDATION_FAILED")
        void invalidChallengeId() throws Exception {
            String token = insertSession();

            HttpResponse<String> notUuid = http.send(post(token, Map.of("challengeId", "abc", "code", CODE)).build(),
                    HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> missing = http.send(post(token, Map.of("code", CODE)).build(),
                    HttpResponse.BodyHandlers.ofString());

            assertThat(notUuid.statusCode()).isEqualTo(400);
            assertThat(code(notUuid)).isEqualTo("VALIDATION_FAILED");
            assertThat(missing.statusCode()).isEqualTo(400);
            assertThat(code(missing)).isEqualTo("VALIDATION_FAILED");
        }
    }

    @Nested
    @DisplayName("가입 진행 상태 조회")
    class Status {

        /** 기준: "가입 진행 상태 조회" (같은 이메일의 확인 결과는 코드 만료 후에도 가입 세션이 유효한 동안 사용할 수 있다) */
        @Test
        @DisplayName("확인한 뒤에는 email, emailVerified true, challenge null이고 코드 만료 뒤에도 유지된다")
        void verifiedSurvivesCodeExpiry() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, CODE);
            verify(token, id, CODE);
            clock.now = NOW.plus(Duration.ofMinutes(15));

            JsonNode status = status(token);

            assertThat(status.get("email").asString()).isEqualTo(EMAIL);
            assertThat(status.get("emailVerified").asBoolean()).isTrue();
            assertThat(status.get("challenge").isNull()).isTrue();
        }

        @Test
        @DisplayName("소비된 확인 결과는 쓰지 않는다")
        void consumedResult() throws Exception {
            String token = insertSession();
            UUID id = insertIssued(token, EMAIL, CODE);
            verify(token, id, CODE);
            jdbc.update("UPDATE email_verifications SET consumed_at = ? WHERE id = ?", Timestamp.from(NOW), id);

            JsonNode status = status(token);

            assertThat(status.get("emailVerified").asBoolean()).isFalse();
            assertThat(status.get("email").isNull()).isTrue();
        }

        /**
         * 기준: design/authentication.md "회원 가입과 동의" (다른 이메일의 코드를 활성화하면 새 확인이 필요하다).
         * 같은 이메일이어도 새 코드를 활성화하면 이전 확인 결과를 무효화한다(총괄 결정, 2026-12-10).
         */
        @Test
        @DisplayName("확인 뒤 새 코드를 활성화하면 이전 확인 결과가 무효가 되고 새 코드 기준으로 바뀐다")
        void newCodeInvalidatesVerified() throws Exception {
            String token = insertSession();
            UUID first = UUID.fromString(json.readTree(sendChallenge(token, EMAIL).body()).get("challengeId").asString());
            assertThat(verify(token, first, lastCode()).statusCode()).isEqualTo(200);

            HttpResponse<String> resent = sendChallenge(token, EMAIL);

            assertThat(resent.statusCode()).isEqualTo(201);
            assertThat(row(first).get("invalidated_at")).isNotNull();
            JsonNode status = status(token);
            assertThat(status.get("emailVerified").asBoolean()).isFalse();
            assertThat(status.get("email").asString()).isEqualTo(EMAIL);
            assertThat(status.get("challenge").get("challengeId").asString())
                    .isEqualTo(json.readTree(resent.body()).get("challengeId").asString());
        }
    }

    private HttpResponse<String> verify(String token, UUID challengeId, String code) throws Exception {
        return http.send(post(token, Map.of("challengeId", challengeId.toString(), "code", code)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> verifyRaw(String token, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(VERIFICATIONS))
                        .header("Origin", ORIGIN)
                        .header("Content-Type", "application/json")
                        .header("Cookie", SignupSessionController.COOKIE_NAME + "=" + token)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder post(String token, Map<String, String> body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(VERIFICATIONS))
                .header("Origin", ORIGIN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (token != null) {
            builder.header("Cookie", SignupSessionController.COOKIE_NAME + "=" + token);
        }
        return builder;
    }

    private HttpResponse<String> sendChallenge(String token, String email) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(SESSIONS + "/current/email-challenges"))
                        .header("Origin", ORIGIN)
                        .header("Content-Type", "application/json")
                        .header("Cookie", SignupSessionController.COOKIE_NAME + "=" + token)
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("email", email))))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode status(String token) throws Exception {
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(uri(SESSIONS + "/current"))
                        .header("Cookie", SignupSessionController.COOKIE_NAME + "=" + token)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        return json.readTree(res.body());
    }

    private String lastCode() {
        return sender.sent().getLast().code();
    }

    private String code(HttpResponse<String> res) {
        return json.readTree(res.body()).get("code").asString();
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private String insertSession() {
        RandomToken token = RandomToken.generate();
        jdbc.update("INSERT INTO signup_sessions (id, session_token_hash, created_at, expires_at) VALUES (uuidv7(), ?, ?, ?)",
                token.hash(), Timestamp.from(NOW.minus(Duration.ofMinutes(5))), Timestamp.from(NOW.plus(Duration.ofMinutes(25))));
        return token.value();
    }

    /** NOW에 활성화된 코드. 만료는 10분 뒤다. */
    private UUID insertIssued(String token, String email, String code) throws Exception {
        UUID id = jdbc.queryForObject("SELECT uuidv7()", UUID.class);
        UUID sessionId = jdbc.queryForObject("SELECT id FROM signup_sessions WHERE session_token_hash = ?", UUID.class,
                RandomToken.hashOf(token));
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, secret_digest, send_status, "
                        + "send_deadline_at, accepted_at, issued_at, expires_at) "
                        + "VALUES (?, 'SIGNUP', 'SIGNUP_SESSION', ?, ?, ?, 'ACCEPTED', ?, ?, ?, ?)",
                id, sessionId, email, hmac(code), Timestamp.from(NOW), Timestamp.from(NOW), Timestamp.from(NOW),
                Timestamp.from(NOW.plus(Duration.ofMinutes(10))));
        return id;
    }

    private Map<String, Object> row(UUID id) {
        return jdbc.queryForMap("SELECT * FROM email_verifications WHERE id = ?", id);
    }

    private byte[] hmac(String code) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hmacKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(code.getBytes(StandardCharsets.UTF_8));
    }

    private void clear() {
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM signup_sessions");
        owner.update("DELETE FROM consent_document_versions");
        jdbc.update("DELETE FROM accounts");
        sender.clear();
        clock.now = NOW;
    }
}
