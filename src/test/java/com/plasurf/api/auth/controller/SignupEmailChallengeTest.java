package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.infra.mail.EmailCodeSender;
import com.plasurf.api.infra.mail.EmailSendResult;
import com.plasurf.api.support.ConsentDocumentFixtures;
import com.plasurf.api.support.Counters;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 가입 인증 코드 발송과, 발송한 코드가 가입 진행 상태 조회에 보이는지를 실제 서버와 DB로 확인한다.
 * 기준: plasurf-docs design/api/openapi/member/signup.yaml sendSignupCode, getSignupStatus,
 *       design/api/authentication.md "가입 인증 코드 발송", "가입 진행 상태 조회", "코드와 링크의 사용 범위",
 *       design/authentication.md "이메일 확인과 발송", design/api/README.md "이메일 코드 오류",
 *       design/data-model.md email_verifications
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "plasurf.allowed-origins=" + SignupEmailChallengeTest.ORIGIN,
            // 시간 초과 경우를 빨리 보려고 줄인다. 기본값은 5초다. 발송 중에 다른 요청을 끝내는 테스트(lateResult)가 있어 더 줄이지 않는다.
            "plasurf.mail.send-timeout=1s"
        })
@Import({PostgresTestDatabase.class, SignupEmailChallengeTest.TestBeans.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("가입 인증 코드 발송")
class SignupEmailChallengeTest {

    static final String ORIGIN = "http://web.test";
    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String SESSIONS = "/api/v1/signup-sessions";
    private static final String CHALLENGES = SESSIONS + "/current/email-challenges";
    private static final String EMAIL = "Surfer@Example.COM";
    private static final String NORMALIZED = "surfer@example.com";

    @Value("${local.server.port}")
    int port;

    @Value("${plasurf.email-code-hmac-key}")
    String hmacKey;

    @Autowired
    JdbcTemplate jdbc;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();

    @Autowired
    ScriptedSender sender;

    @Autowired
    MovableClock clock;

    @Autowired
    MeterRegistry meters;

    // 결과 기록 트랜잭션(executeWithoutResult)만 실패시키려고 감싼다. 다른 호출은 진짜로 실행된다.
    @MockitoSpyBean
    TransactionTemplate transaction;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {
        @Bean
        @Primary
        MovableClock movableClock() {
            return new MovableClock();
        }

        @Bean
        @Primary
        ScriptedSender scriptedSender() {
            return new ScriptedSender();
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

    /** 결과와 지연을 테스트가 정하는 발송기. 받은 코드를 남긴다. */
    static class ScriptedSender implements EmailCodeSender {
        final List<String[]> sent = new CopyOnWriteArrayList<>();
        volatile EmailSendResult result = EmailSendResult.ACCEPTED;
        volatile Duration delay = Duration.ZERO;
        volatile Runnable duringSend = () -> { };

        @Override
        public EmailSendResult send(String email, String code) {
            sent.add(new String[] {email, code});
            duringSend.run();
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (result == EmailSendResult.FAILED) {
                throw new IllegalStateException("발송 실패 흉내");
            }
            return result;
        }

        String lastCode() {
            return sent.getLast()[1];
        }

        void reset() {
            sent.clear();
            result = EmailSendResult.ACCEPTED;
            delay = Duration.ZERO;
            duringSend = () -> { };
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
    @DisplayName("201과 challengeId, 10분 뒤 만료 시각, 캐시 금지를 응답하고 접수된 활성 행을 남긴다")
    void sendsCode(CapturedOutput output) throws Exception {
        String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);
        LogCheck logs = LogCheck.fromNow(output);

        HttpResponse<String> res = send(token, EMAIL);

        assertThat(res.statusCode()).isEqualTo(201);
        assertThat(res.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        JsonNode body = json.readTree(res.body());
        assertThat(body.get("expiresAt").asString()).isEqualTo("2026-12-10T03:10:00Z");
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM email_verifications");
        assertThat(row.get("id").toString()).isEqualTo(body.get("challengeId").asString());
        assertThat(row.get("purpose")).isEqualTo("SIGNUP");
        assertThat(row.get("target_type")).isEqualTo("SIGNUP_SESSION");
        assertThat(row.get("target_id")).isEqualTo(sessionId(token));
        assertThat(row.get("email")).isEqualTo(NORMALIZED);
        assertThat(row.get("send_status")).isEqualTo("ACCEPTED");
        assertThat(instant(row, "accepted_at")).isEqualTo(NOW);
        assertThat(instant(row, "issued_at")).isEqualTo(NOW);
        assertThat(instant(row, "expires_at")).isEqualTo(NOW.plus(Duration.ofMinutes(10)));
        assertThat(row.get("invalidated_at")).isNull();
        // 코드: 6자리 숫자 문자열이고, 원문 대신 HMAC만 저장한다.
        String code = sender.lastCode();
        assertThat(code).matches("[0-9]{6}");
        assertThat(sender.sent.getLast()[0]).isEqualTo(NORMALIZED);
        assertThat((byte[]) row.get("secret_digest")).isEqualTo(hmac(code)).isNotEqualTo(code.getBytes(StandardCharsets.UTF_8));
        // 로그에 코드와 이메일 원문이 없다 (docs/code-guide.md "9. 로그").
        // 이 요청 동안의 로그만 본다.
        logs.lacksCode("코드", code).lacksIgnoringCase("이메일", NORMALIZED);
    }

    /** 기준: design/authentication.md "이메일 확인과 발송" 4 (새 코드 활성화와 이전 코드 무효화를 함께 커밋한다) */
    @Test
    @DisplayName("다시 보내면 새 코드가 활성화되고 같은 세션의 이전 코드는 무효가 된다")
    void resendInvalidatesPrevious() throws Exception {
        String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);
        String first = challengeId(send(token, EMAIL));

        String second = challengeId(send(token, "other@example.com"));

        assertThat(second).isNotEqualTo(first);
        assertThat(invalidatedAt(first)).isEqualTo(NOW);
        assertThat(invalidatedAt(second)).isNull();
        JsonNode status = json.readTree(status(token).body());
        assertThat(status.get("email").asString()).isEqualTo("other@example.com");
        assertThat(status.get("challenge").get("challengeId").asString()).isEqualTo(second);
    }

    /**
     * 기준: design/authentication.md "이메일 확인과 발송" 4 (늦게 도착한 발급 결과가 더 최근의 활성 코드를 덮어쓰지 않게 한다)
     * 이메일이 다르면 두 요청의 이메일 잠금이 겹치지 않아, 순서는 요청 순서 비교만으로 지켜야 한다(#21).
     */
    @Test
    @DisplayName("같은 세션에서 다른 이메일로 다시 요청한 사이에 먼저 요청한 발송이 늦게 끝나면 503이고 나중에 요청한 코드가 유효하다")
    void lateResult() throws Exception {
        String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);
        // 나중 요청은 먼저 요청의 발송 제한 시간(1초) 안에 끝나야 한다. 처음 실행하는 경로가 느려 넘기지 않게 한 번 보내 둔다.
        challengeId(send(token, EMAIL));
        AtomicReference<String> later = new AtomicReference<>();
        sender.duringSend = () -> {
            // 나중 요청의 발송에서는 다시 실행하지 않는다.
            sender.duringSend = () -> { };
            later.set(challengeId(call(() -> send(token, "other@example.com"))));
        };

        HttpResponse<String> late = send(token, EMAIL);

        assertThat(late.statusCode()).isEqualTo(503);
        assertThat(json.readTree(late.body()).get("code").asString()).isEqualTo("EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE");
        assertThat(invalidatedAt(later.get())).isNull();
        assertThat(jdbc.queryForObject("SELECT issued_at IS NOT NULL FROM email_verifications WHERE id = ?", Boolean.class,
                UUID.fromString(later.get()))).isTrue();
        // 발송 시간 초과로 난 503이 아니라, 접수됐지만 활성화하지 않은 것이다.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM email_verifications WHERE issued_at IS NULL AND accepted_at IS NOT NULL",
                Integer.class)).isEqualTo(1);
    }

    /**
     * 리뷰 지적(PR #20): 활성화할 때 세션을 다시 확인한다. 발송 중 만료되면 접수 기록은 남기고 코드는 활성화하지 않는다.
     * 기준: design/api/authentication.md "회원 가입" (만료·소비된 세션은 401 SIGNUP_SESSION_UNAVAILABLE)
     */
    @Test
    @DisplayName("발송 중 가입 세션이 만료되면 401이고 접수 기록만 남는다")
    void sessionExpiresDuringSend() throws Exception {
        String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);
        sender.duringSend = () -> jdbc.update("UPDATE signup_sessions SET expires_at = ?", Timestamp.from(NOW));

        HttpResponse<String> res = send(token, EMAIL);

        assertThat(res.statusCode()).isEqualTo(401);
        assertThat(json.readTree(res.body()).get("code").asString()).isEqualTo("SIGNUP_SESSION_UNAVAILABLE");
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM email_verifications");
        assertThat(row.get("send_status")).isEqualTo("ACCEPTED");
        assertThat(row.get("accepted_at")).isNotNull();
        assertThat(row.get("issued_at")).isNull();
    }

    /**
     * 리뷰 지적(PR #20 2차): 세션 잠금을 기다리는 동안 세션이 만료되면 잠금 전에 읽은 시각으로 통과하면 안 된다.
     * 재현: 발송 중에 다른 연결이 세션 행을 잠그고, 활성화가 그 잠금을 기다리기 시작하면 시계를 만료 뒤로 옮기고 푼다.
     */
    @Test
    @DisplayName("세션 잠금을 기다리는 동안 만료되면 401이고 접수 기록만 남는다")
    void sessionExpiresWhileWaitingForLock() throws Exception {
        String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);
        CountDownLatch locked = new CountDownLatch(1);
        Thread locker = new Thread(() -> holdSessionLockUntilWaited(locked, NOW.plus(Duration.ofMinutes(21))));
        sender.duringSend = () -> {
            locker.start();
            await(locked);
        };

        HttpResponse<String> res = send(token, EMAIL);
        locker.join(10_000);

        assertThat(res.statusCode()).isEqualTo(401);
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM email_verifications");
        assertThat(row.get("send_status")).isEqualTo("ACCEPTED");
        assertThat(row.get("issued_at")).isNull();
    }

    /** 리뷰 지적(PR #20 2차): 결과 기록이 DB 오류로 실패해도 500이 아니라 503이고 기존 활성 코드는 그대로다. */
    @Test
    @DisplayName("발송 결과 기록이 실패하면 503이고 기존 활성 코드는 그대로다")
    void recordFailure() throws Exception {
        String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);
        String active = challengeId(send(token, EMAIL));
        doThrow(new CannotCreateTransactionException("DB 연결 실패 흉내")).when(transaction).executeWithoutResult(any());

        HttpResponse<String> res = send(token, EMAIL);

        assertThat(res.statusCode()).isEqualTo(503);
        assertThat(json.readTree(res.body()).get("code").asString()).isEqualTo("EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE");
        assertThat(invalidatedAt(active)).isNull();
        assertThat(jdbc.queryForObject("SELECT send_status FROM email_verifications WHERE id <> ?", String.class,
                UUID.fromString(active))).isEqualTo("PENDING");
    }

    /** 기준: design/api/README.md "이메일 코드 오류" (발송 실패·접수 미확인 → 503, 사용 중인 코드는 원래 만료 시각까지 유효) */
    @Nested
    @DisplayName("발송을 확인하지 못하면 503이고 기존 활성 코드는 그대로다")
    class DeliveryUnavailable {

        @Test
        @DisplayName("발송 실패는 FAILED")
        void failed() throws Exception {
            assertUnavailable(EmailSendResult.FAILED, Duration.ZERO, "FAILED");
        }

        @Test
        @DisplayName("제한 시간 초과는 UNKNOWN")
        void timedOut() throws Exception {
            assertUnavailable(EmailSendResult.ACCEPTED, Duration.ofSeconds(2), "UNKNOWN");
        }

        private void assertUnavailable(EmailSendResult result, Duration delay, String status) throws Exception {
            String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);
            String active = challengeId(send(token, EMAIL));
            sender.result = result;
            sender.delay = delay;

            HttpResponse<String> res = send(token, EMAIL);

            assertThat(res.statusCode()).isEqualTo(503);
            assertThat(json.readTree(res.body()).get("code").asString()).isEqualTo("EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE");
            assertThat(res.headers().firstValue("Cache-Control")).hasValue("private, no-store");
            Map<String, Object> failed = jdbc.queryForMap("SELECT * FROM email_verifications WHERE id <> ?", UUID.fromString(active));
            assertThat(failed.get("send_status")).isEqualTo(status);
            assertThat(failed.get("accepted_at")).isNull();
            assertThat(failed.get("issued_at")).isNull();
            assertThat(invalidatedAt(active)).isNull();
            assertThat(json.readTree(status(token).body()).get("challenge").get("challengeId").asString()).isEqualTo(active);
        }
    }

    /** 기준: design/authentication.md "이메일 확인과 발송" 1, 2 (정규화 이메일 기준 직전 10분 accepted_at 최대 5건) */
    @Nested
    @DisplayName("발송 한도")
    class RateLimit {

        @Test
        @DisplayName("직전 10분 접수가 5건이면 429와 가장 이른 접수가 빠지는 때까지의 Retry-After(초, 올림)를 응답하고 행을 만들지 않는다")
        void limited() throws Exception {
            // 다른 가입 세션에서 같은 이메일로 접수된 건도 같이 센다.
            String other = insertSession(NOW.plus(Duration.ofMinutes(20)), null);
            insertAccepted(other, NOW.minus(Duration.ofMinutes(9)).minusMillis(30_500));
            for (int i = 1; i <= 4; i++) {
                insertAccepted(other, NOW.minus(Duration.ofMinutes(i)));
            }
            String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);

            double rateLimited = rateLimited();

            HttpResponse<String> res = send(token, " SURFER@example.com ");

            assertThat(rateLimited()).isEqualTo(rateLimited + 1);

            assertThat(res.statusCode()).isEqualTo(429);
            assertThat(json.readTree(res.body()).get("code").asString()).isEqualTo("EMAIL_CHALLENGE_RATE_LIMITED");
            assertThat(res.headers().firstValue("Retry-After")).hasValue("30");
            assertThat(res.headers().firstValue("Cache-Control")).hasValue("private, no-store");
            assertThat(rowCount()).isEqualTo(5);
            assertThat(sender.sent).isEmpty();
        }

        @Test
        @DisplayName("정확히 10분 전 접수는 세지 않는다")
        void windowBoundary() throws Exception {
            String other = insertSession(NOW.plus(Duration.ofMinutes(20)), null);
            insertAccepted(other, NOW.minus(Duration.ofMinutes(10)));
            for (int i = 1; i <= 4; i++) {
                insertAccepted(other, NOW.minus(Duration.ofMinutes(i)));
            }
            String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);

            assertThat(send(token, EMAIL).statusCode()).isEqualTo(201);
        }

        /**
         * 리뷰 지적(PR #20): 시한은 등록 시각부터 재는데 발송은 커밋 뒤에 시작하고 결과 기록은 더 늦다.
         * 결과를 기록하기 전에 시한이 지난 PENDING을 세지 않으면 그 사이 들어온 요청이 한도를 넘긴다.
         */
        @Test
        @DisplayName("시한이 지났지만 결과를 아직 기록하지 않은 PENDING도 센다")
        void countsPendingPastDeadline() throws Exception {
            String other = insertSession(NOW.plus(Duration.ofMinutes(20)), null);
            for (int i = 1; i <= 4; i++) {
                insertAccepted(other, NOW.minus(Duration.ofMinutes(i)));
            }
            insertPending(other, NOW.minusMillis(1));
            String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);

            HttpResponse<String> res = send(token, EMAIL);

            assertThat(res.statusCode()).isEqualTo(429);
            assertThat(sender.sent).isEmpty();
        }

        @Test
        @DisplayName("다른 세션에서 같은 이메일로 8개를 동시에 보내도 접수는 5건이다")
        void concurrent() throws Exception {
            List<String> tokens = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                tokens.add(insertSession(NOW.plus(Duration.ofMinutes(20)), null));
            }
            sender.delay = Duration.ofMillis(50);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> results = new ArrayList<>();

            try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
                for (String token : tokens) {
                    results.add(pool.submit(() -> {
                        start.await();
                        return send(token, EMAIL).statusCode();
                    }));
                }
                start.countDown();
            }

            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get());
            }
            assertThat(statuses).containsOnly(201, 429).filteredOn(s -> s == 201).hasSize(5);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM email_verifications WHERE accepted_at IS NOT NULL", Integer.class)).isEqualTo(5);
        }
    }

    /** 기준: design/api/authentication.md "회원 가입" (가입 세션이 없거나 만료·소비 → 401 SIGNUP_SESSION_UNAVAILABLE) */
    @Nested
    @DisplayName("쓸 수 없는 가입 세션이면 401이고 행을 만들지 않는다")
    class UnavailableSession {

        @Test
        @DisplayName("쿠키 없음")
        void noCookie() throws Exception {
            assertUnavailable(null);
        }

        @Test
        @DisplayName("만료된 세션")
        void expired() throws Exception {
            assertUnavailable(insertSession(NOW, null));
        }

        @Test
        @DisplayName("소비된 세션")
        void consumed() throws Exception {
            assertUnavailable(insertSession(NOW.plus(Duration.ofMinutes(20)), NOW.minus(Duration.ofMinutes(1))));
        }

        private void assertUnavailable(String token) throws Exception {
            HttpResponse<String> res = send(token, EMAIL);

            assertThat(res.statusCode()).isEqualTo(401);
            assertThat(json.readTree(res.body()).get("code").asString()).isEqualTo("SIGNUP_SESSION_UNAVAILABLE");
            assertThat(rowCount()).isZero();
        }
    }

    @Test
    @DisplayName("이메일 형식이 틀리면 400 VALIDATION_FAILED이고 행을 만들지 않는다")
    void invalidEmail() throws Exception {
        String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);

        HttpResponse<String> res = send(token, "not-an-email");

        assertThat(res.statusCode()).isEqualTo(400);
        assertThat(json.readTree(res.body()).get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(rowCount()).isZero();
    }

    @Test
    @DisplayName("Origin이 허용 출처가 아니면 403이고 행을 만들지 않는다")
    void rejectsOrigin() throws Exception {
        String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);

        HttpResponse<String> res = http.send(post(token, EMAIL).setHeader("Origin", "http://evil.test").build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(res.statusCode()).isEqualTo(403);
        assertThat(rowCount()).isZero();
    }

    /** 기준: design/api/authentication.md "가입 진행 상태 조회" (challenge는 확인 대기 중인 활성 코드가 있을 때만) */
    @Test
    @DisplayName("활성 코드가 만료되면 상태 조회의 email과 challenge는 null이다")
    void statusAfterExpiry() throws Exception {
        String token = insertSession(NOW.plus(Duration.ofMinutes(20)), null);
        String id = challengeId(send(token, EMAIL));
        jdbc.update("UPDATE email_verifications SET expires_at = ? WHERE id = ?", Timestamp.from(NOW), UUID.fromString(id));

        JsonNode status = json.readTree(status(token).body());

        assertThat(status.get("email").isNull()).isTrue();
        assertThat(status.get("challenge").isNull()).isTrue();
        assertThat(status.get("emailVerified").asBoolean()).isFalse();
    }

    /** 가입 시작 응답의 Set-Cookie를 그대로 받아 넘긴다. 쿠키 이름과 경로가 세 API에서 맞는지 본다(PR #18 리뷰 제안). */
    @Test
    @DisplayName("가입 시작 쿠키로 코드를 보내면 상태 조회에 그 이메일과 코드가 보인다")
    void roundTrip() throws Exception {
        HttpResponse<String> started = http.send(HttpRequest.newBuilder(uri(SESSIONS))
                        .header("Origin", ORIGIN)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        String cookie = started.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];

        HttpResponse<String> sent = http.send(HttpRequest.newBuilder(uri(CHALLENGES))
                        .header("Origin", ORIGIN)
                        .header("Cookie", cookie)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"" + EMAIL + "\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> status = http.send(HttpRequest.newBuilder(uri(SESSIONS + "/current"))
                        .header("Cookie", cookie)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(sent.statusCode()).isEqualTo(201);
        JsonNode body = json.readTree(status.body());
        assertThat(body.get("email").asString()).isEqualTo(NORMALIZED);
        assertThat(body.get("emailVerified").asBoolean()).isFalse();
        assertThat(body.get("challenge").get("challengeId").asString()).isEqualTo(challengeId(sent));
        assertThat(body.get("challenge").get("expiresAt").asString()).isEqualTo("2026-12-10T03:10:00Z");
    }

    private HttpResponse<String> send(String token, String email) throws Exception {
        return http.send(post(token, email).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder post(String token, String email) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(CHALLENGES))
                .header("Origin", ORIGIN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("email", email))));
        if (token != null) {
            builder.header("Cookie", SignupSessionController.COOKIE_NAME + "=" + token);
        }
        return builder;
    }

    private HttpResponse<String> status(String token) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(SESSIONS + "/current"))
                        .header("Cookie", SignupSessionController.COOKIE_NAME + "=" + token)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private String challengeId(HttpResponse<String> res) {
        assertThat(res.statusCode()).isEqualTo(201);
        return json.readTree(res.body()).get("challengeId").asString();
    }

    private String insertSession(Instant expiresAt, Instant consumedAt) {
        RandomToken token = RandomToken.generate();
        jdbc.update("INSERT INTO signup_sessions (id, session_token_hash, created_at, expires_at, consumed_at) "
                        + "VALUES (uuidv7(), ?, ?, ?, ?)",
                token.hash(), Timestamp.from(expiresAt.minus(Duration.ofMinutes(30))), Timestamp.from(expiresAt),
                consumedAt == null ? null : Timestamp.from(consumedAt));
        return token.value();
    }

    private UUID sessionId(String token) {
        return jdbc.queryForObject("SELECT id FROM signup_sessions WHERE session_token_hash = ?", UUID.class,
                RandomToken.hashOf(token));
    }

    private void insertAccepted(String token, Instant acceptedAt) {
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, secret_digest, send_status, "
                        + "send_deadline_at, accepted_at) VALUES (uuidv7(), 'SIGNUP', 'SIGNUP_SESSION', ?, ?, ?, 'ACCEPTED', ?, ?)",
                sessionId(token), NORMALIZED, new byte[32], Timestamp.from(acceptedAt), Timestamp.from(acceptedAt));
    }

    private void insertPending(String token, Instant sendDeadlineAt) {
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, secret_digest, send_status, "
                        + "send_deadline_at) VALUES (uuidv7(), 'SIGNUP', 'SIGNUP_SESSION', ?, ?, ?, 'PENDING', ?)",
                sessionId(token), NORMALIZED, new byte[32], Timestamp.from(sendDeadlineAt));
    }

    private Instant invalidatedAt(String id) {
        Timestamp value = jdbc.queryForObject("SELECT invalidated_at FROM email_verifications WHERE id = ?", Timestamp.class,
                UUID.fromString(id));
        return value == null ? null : value.toInstant();
    }

    private int rowCount() {
        return jdbc.queryForObject("SELECT count(*) FROM email_verifications", Integer.class);
    }

    private static Instant instant(Map<String, Object> row, String column) {
        return ((Timestamp) row.get(column)).toInstant();
    }

    private byte[] hmac(String code) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hmacKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(code.getBytes(StandardCharsets.UTF_8));
    }

    /** 세션 행을 잠그고, 다른 연결이 그 잠금을 기다리기 시작하면 시계를 movedTo로 옮긴 뒤 푼다. */
    private void holdSessionLockUntilWaited(CountDownLatch locked, Instant movedTo) {
        try (var connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            connection.createStatement().execute("SELECT id FROM signup_sessions FOR UPDATE");
            locked.countDown();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < until && jdbc.queryForObject(
                    "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Integer.class) == 0) {
                Thread.sleep(20);
            }
            clock.now = movedTo;
            connection.commit();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> T call(Callable<T> call) {
        try {
            return call.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void clear() {
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM signup_sessions");
        owner.update("DELETE FROM consent_document_versions");
        sender.reset();
        clock.now = NOW;
    }

    private double rateLimited() {
        return Counters.value(meters, "plasurf.mail.rate_limited", "realm", "MEMBER", "purpose", "SIGNUP");
    }
}
