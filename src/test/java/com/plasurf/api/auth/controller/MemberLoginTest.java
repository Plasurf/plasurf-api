package com.plasurf.api.auth.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.plasurf.api.auth.controller.MemberSessionControllerTest.MovableClock;
import com.plasurf.api.auth.entity.LinkToken;
import com.plasurf.api.auth.service.EmailCodeDigester;
import com.plasurf.api.auth.service.LoginConcurrencyLimiter;
import com.plasurf.api.auth.service.LoginThrottleDigester;
import com.plasurf.api.auth.service.PasswordHasher;
import com.plasurf.api.common.web.MemberLocks;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 이메일과 비밀번호 로그인. 실패 누적과 차단 수치의 세부는 LoginThrottleServiceTest, 출처 IP 규칙은 SourceAddressTest가 본다.
 * 여기서는 HTTP 응답(상태, 코드, 헤더, 쿠키), 비밀번호 검증 전 차단, 실패 기록의 커밋, 성공 시 초기화를 확인한다.
 * 주의: 토큰과 오류 본문이 실패 출력에 나오지 않게 본문은 code만 보고, 쿠키는 속성만 본다. 주소는 문서용 예시 범위만 쓴다.
 * 기준: plasurf-docs design/api/authentication.md "이메일과 비밀번호로 로그인", design/authentication.md "로그인 실패 제한",
 *       design/api/openapi/member/authentication.yaml signInWithPassword, LoginRequest, AccessSession
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "plasurf.allowed-origins=" + MemberLoginTest.ORIGIN)
@Import({PostgresTestDatabase.class, MemberLoginTest.TestBeans.class})
@DisplayName("이메일 로그인 API")
class MemberLoginTest {

    static final String ORIGIN = "http://web.test";
    private static final Instant NOW = MemberSessionControllerTest.NOW;
    private static final String EMAIL = "member@example.com";
    private static final String PASSWORD = "correct horse battery";
    /** 127.0.0.1로 접속해 remoteAddr를 고정한다. localhost는 IPv6(::1)로 붙을 수 있다. */
    private static final String LOCAL = "127.0.0.1";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MovableClock clock;

    /** 차단과 동시 요청에서 비밀번호 검증 횟수를 세려고 감싼다. 해시와 검증 동작은 그대로다. */
    @MockitoSpyBean
    PasswordHasher passwordHasher;

    @Autowired
    LoginConcurrencyLimiter concurrencyLimiter;

    @Autowired
    MemberLocks memberLocks;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    LoginThrottleDigester digester;

    @Autowired
    EmailCodeDigester linkDigester;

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
    @DisplayName("200 { accessToken, expiresAt, profileId(기본 프로필) }, 캐시 금지, 가입 완료와 같은 속성의 갱신 쿠키")
    void signsIn() throws Exception {
        UUID account = insertMember(EMAIL, "ACTIVE", PASSWORD);
        UUID profile = insertProfile(account);

        HttpResponse<String> res = login(body(EMAIL, PASSWORD));

        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode body = json.readTree(res.body());
        assertThat(body.get("profileId").asString()).isEqualTo(profile.toString());
        assertThat(Instant.parse(body.get("expiresAt").asString())).isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(cookieAttributes(res, "plasurf_refresh")).containsExactlyInAnyOrder("Path=/api/v1", "Max-Age=604800", "Secure", "HttpOnly", "SameSite=Lax");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member_sessions WHERE account_id = ?", Integer.class, account)).isEqualTo(1);
        assertThat(meStatus(body.get("accessToken").asString())).as("발급한 토큰으로 내 계정 조회").isEqualTo(200);
    }

    @Test
    @DisplayName("이메일은 가입과 같이 앞뒤 공백을 지우고 소문자로 맞춰 찾는다")
    void normalizesEmail() throws Exception {
        insertProfile(insertMember(EMAIL, "ACTIVE", PASSWORD));

        assertThat(login(body("  Member@Example.COM ", PASSWORD)).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("4회 실패 뒤 5번째도 401이고, 6번째는 맞는 비밀번호여도 비밀번호를 보기 전에 429와 Retry-After 60")
    void blocksAfterFifthFailure() throws Exception {
        insertProfile(insertMember(EMAIL, "ACTIVE", PASSWORD));
        for (int i = 1; i <= 5; i++) {
            assertError(login(body(EMAIL, "wrong password")), 401, "INVALID_CREDENTIALS");
        }

        clearInvocations(passwordHasher);

        HttpResponse<String> blocked = login(body(EMAIL, PASSWORD));

        assertError(blocked, 429, "LOGIN_RATE_LIMITED");
        verify(passwordHasher, never()).matches(any(), any());
        assertThat(blocked.headers().firstValue("Retry-After")).contains("60");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member_sessions", Integer.class)).isZero();
    }

    @Test
    @DisplayName("같은 이메일로 8개가 동시에 와도 비밀번호 검증은 5번이고 나머지는 429다")
    void limitsConcurrentAttempts() throws Exception {
        insertProfile(insertMember(EMAIL, "ACTIVE", PASSWORD));
        clearInvocations(passwordHasher);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + LOCAL + ":" + port + "/api/v1/auth/session"))
                .header("Content-Type", "application/json").header("Origin", ORIGIN)
                .POST(HttpRequest.BodyPublishers.ofString(body(EMAIL, "wrong password"))).build();

        List<CompletableFuture<HttpResponse<String>>> sent = IntStream.range(0, 8)
                .mapToObj(i -> http.sendAsync(request, HttpResponse.BodyHandlers.ofString())).toList();
        List<Integer> statuses = sent.stream().map(CompletableFuture::join).map(HttpResponse::statusCode).sorted().toList();

        assertThat(statuses).containsExactly(401, 401, 401, 401, 401, 429, 429, 429);
        verify(passwordHasher, times(5)).matches(any(), any());
    }

    @Test
    @DisplayName("같은 이메일을 출처 8곳에서 동시에 보내도 이메일 잠금으로 검증은 5번이다")
    void limitsConcurrentAttemptsAcrossSources() throws Exception {
        insertProfile(insertMember(EMAIL, "ACTIVE", PASSWORD));
        clearInvocations(passwordHasher);

        List<CompletableFuture<HttpResponse<String>>> sent = IntStream.range(0, 8)
                .mapToObj(i -> http.sendAsync(HttpRequest.newBuilder(URI.create("http://" + LOCAL + ":" + port + "/api/v1/auth/session"))
                        .header("Content-Type", "application/json").header("Origin", ORIGIN)
                        .header("X-Forwarded-For", "198.51.100." + (i + 1) + ", 10.0.0.1")
                        .POST(HttpRequest.BodyPublishers.ofString(body(EMAIL, "wrong password"))).build(), HttpResponse.BodyHandlers.ofString()))
                .toList();
        List<Integer> statuses = sent.stream().map(CompletableFuture::join).map(HttpResponse::statusCode).sorted().toList();

        assertThat(statuses).containsExactly(401, 401, 401, 401, 401, 429, 429, 429);
        verify(passwordHasher, times(5)).matches(any(), any());
    }

    @Test
    @DisplayName("출처 실패가 99회일 때 다른 이메일 4개가 같은 출처에서 동시에 와도 출처 잠금으로 검증은 1번이다")
    void limitsConcurrentAttemptsFromSameSource() throws Exception {
        jdbc.update("INSERT INTO login_throttles (realm, scope_type, scope_key, window_started_at, failure_count, penalty_level, blocked_until, "
                        + "last_failed_at, expires_at) VALUES ('MEMBER', 'SOURCE', ?, ?, 99, 0, NULL, ?, ?)",
                digester.digest(LOCAL), ts(NOW), ts(NOW), ts(NOW.plus(Duration.ofHours(24))));
        clearInvocations(passwordHasher);

        List<CompletableFuture<HttpResponse<String>>> sent = IntStream.range(0, 4)
                .mapToObj(i -> http.sendAsync(HttpRequest.newBuilder(URI.create("http://" + LOCAL + ":" + port + "/api/v1/auth/session"))
                        .header("Content-Type", "application/json").header("Origin", ORIGIN)
                        .POST(HttpRequest.BodyPublishers.ofString(body("user" + i + "@example.com", "wrong password"))).build(),
                        HttpResponse.BodyHandlers.ofString()))
                .toList();
        List<Integer> statuses = sent.stream().map(CompletableFuture::join).map(HttpResponse::statusCode).sorted().toList();

        assertThat(statuses).containsExactly(401, 429, 429, 429);
        verify(passwordHasher, times(1)).matches(any(), any());
    }

    @Test
    @DisplayName("동시 처리 자리가 2초 안에 나지 않으면 DB를 쓰지 않고 429와 Retry-After 1이다")
    void rejectsWhenBusy() throws Exception {
        insertProfile(insertMember(EMAIL, "ACTIVE", PASSWORD));
        clearInvocations(passwordHasher);
        int held = 0;
        try {
            // 한도 3보다 하나 더 잡아 봐야 자리가 3개를 넘지 않는지 알 수 있다.
            while (held < 4 && concurrencyLimiter.tryAcquire()) {
                held++;
            }

            HttpResponse<String> busy = login(body(EMAIL, PASSWORD));

            assertError(busy, 429, "LOGIN_RATE_LIMITED");
            assertThat(busy.headers().firstValue("Retry-After")).contains("1");
            verify(passwordHasher, never()).matches(any(), any());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM login_throttles", Integer.class)).isZero();
        } finally {
            for (int i = 0; i < held; i++) {
                concurrencyLimiter.release();
            }
        }
        assertThat(held).isEqualTo(3);
    }

    @Test
    @DisplayName("없는 이메일도 같은 401로 실패가 쌓이고 6번째는 429다")
    void throttlesUnknownEmail() throws Exception {
        for (int i = 1; i <= 5; i++) {
            assertError(login(body("nobody@example.com", PASSWORD)), 401, "INVALID_CREDENTIALS");
        }

        assertError(login(body("nobody@example.com", PASSWORD)), 429, "LOGIN_RATE_LIMITED");
    }

    @Test
    @DisplayName("비밀번호가 없는 계정과 파기 중인 계정은 맞는 비밀번호여도 401이고 실패로 센다")
    void rejectsAccountWithoutPasswordOrInactive() throws Exception {
        insertProfile(insertMember("social@example.com", "ACTIVE", null));
        insertMember("purging@example.com", "PURGING", PASSWORD);

        assertError(login(body("social@example.com", PASSWORD)), 401, "INVALID_CREDENTIALS");
        assertError(login(body("purging@example.com", PASSWORD)), 401, "INVALID_CREDENTIALS");

        assertThat(failureCount("ACCOUNT", "social@example.com")).isEqualTo(1);
        assertThat(failureCount("ACCOUNT", "purging@example.com")).isEqualTo(1);
    }

    /**
     * 탈퇴 예약 중인 계정(복구 마감은 NOW + 30일). 탈퇴 완료 계정은 이메일이 비어 없는 이메일과 같다(스키마 CHECK).
     * 근거: plasurf-docs design/api/authentication.md "이메일과 비밀번호로 로그인"(탈퇴 예약 중), design/authentication.md "탈퇴 복구 인증",
     *       "로그인 실패 제한"(복구 인증을 발급한 로그인은 성공과 같이 처리), infrastructure/deployment.md "쿠키와 요청 출처 검증"
     */
    @Nested
    @DisplayName("탈퇴 예약 중인 계정은")
    class WithdrawalPending {

        private static final Instant DEADLINE = NOW.plus(Duration.ofDays(30));
        private UUID account;

        @BeforeEach
        void insertPending() {
            account = insertMember(EMAIL, "WITHDRAWAL_PENDING", PASSWORD);
            insertProfile(account);
        }

        @Test
        @DisplayName("맞는 비밀번호면 409 WITHDRAWAL_PENDING과 10분짜리 복구 쿠키만 주고, 세션 없이 이메일 집계만 지운다")
        void issuesRecoveryCookie() throws Exception {
            for (int i = 0; i < 3; i++) {
                assertError(login(body(EMAIL, "wrong password")), 401, "INVALID_CREDENTIALS");
            }

            HttpResponse<String> res = login(body(EMAIL, PASSWORD));

            assertRecoveryCookie(res, "Max-Age=600");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM member_sessions", Integer.class)).isZero();
            assertThat(failureCount("ACCOUNT", EMAIL)).as("이메일 행 없음").isNull();
            assertThat(failureCount("SOURCE", LOCAL)).isEqualTo(3);
            assertThat(jdbc.queryForObject("SELECT status FROM accounts WHERE id = ?", String.class, account)).isEqualTo("WITHDRAWAL_PENDING");
        }

        @Test
        @DisplayName("마감이 10분 안이면 쿠키도 마감까지고, 마감 정각부터는 401이고 실패로 센다")
        void stopsAtDeadline() throws Exception {
            clock.set(DEADLINE.minusSeconds(1));
            assertRecoveryCookie(login(body(EMAIL, PASSWORD)), "Max-Age=1");

            clock.set(DEADLINE);

            assertError(login(body(EMAIL, PASSWORD)), 401, "INVALID_CREDENTIALS");
            assertThat(failureCount("ACCOUNT", EMAIL)).isEqualTo(1);
        }

        /** 로그인은 시각을 읽은 뒤에 계정 행을 기다린다. 그 시각으로 마감을 보면 지난 마감에 409를 준다. */
        @Test
        @DisplayName("계정 잠금을 기다리는 사이 마감이 지나면 401이다")
        void deadlinePassesWhileWaiting() throws Exception {
            clock.set(DEADLINE.minusSeconds(1));
            CompletableFuture<HttpResponse<String>> login;
            try (HeldLock lock = HeldLock.on("SELECT id FROM accounts WHERE id = '" + account + "' FOR UPDATE")) {
                login = http.sendAsync(loginRequest(body(EMAIL, PASSWORD)), HttpResponse.BodyHandlers.ofString());
                lock.awaitWaiters(1);
                clock.set(DEADLINE);
            }

            assertError(login.get(10, TimeUnit.SECONDS), 401, "INVALID_CREDENTIALS");
        }

        private void assertRecoveryCookie(HttpResponse<String> res, String maxAge) {
            assertThat(res.statusCode()).as("상태 코드").isEqualTo(409);
            assertThat(json.readTree(res.body()).get("code").asString()).as("오류 코드").isEqualTo("WITHDRAWAL_PENDING");
            assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
            assertThat(cookieAttributes(res, "plasurf_withdrawal_recovery")).containsExactlyInAnyOrder(
                    "Path=/api/v1/auth/withdrawal-recovery", maxAge, "Secure", "HttpOnly", "SameSite=Lax");
        }
    }

    @Test
    @DisplayName("성공하면 이메일 집계만 지우고 출처 집계는 남긴다")
    void clearsOnlyAccountOnSuccess() throws Exception {
        insertProfile(insertMember(EMAIL, "ACTIVE", PASSWORD));
        for (int i = 0; i < 3; i++) {
            login(body(EMAIL, "wrong password"));
        }

        assertThat(login(body(EMAIL, PASSWORD)).statusCode()).isEqualTo(200);

        assertThat(failureCount("ACCOUNT", EMAIL)).as("이메일 행 없음").isNull();
        assertThat(failureCount("SOURCE", LOCAL)).isEqualTo(3);
    }

    @Test
    @DisplayName("Retry-After는 남은 초를 올림한다: 차단 0.5초 뒤면 59.5초라 60")
    void roundsRetryAfterUp() throws Exception {
        for (int i = 0; i < 5; i++) {
            login(body(EMAIL, "wrong password"));
        }
        clock.set(NOW.plusMillis(500));

        clearInvocations(passwordHasher);

        HttpResponse<String> blocked = login(body(EMAIL, PASSWORD));

        assertError(blocked, 429, "LOGIN_RATE_LIMITED");
        verify(passwordHasher, never()).matches(any(), any());
        assertThat(blocked.headers().firstValue("Retry-After")).contains("60");
    }

    @Test
    @DisplayName("출처는 X-Forwarded-For 끝에서 두 번째 값이다. 값이 0개나 1개면 접속 주소를 쓴다")
    void readsSourceFromForwardedFor() throws Exception {
        login(body("a@example.com", PASSWORD));
        login(body("b@example.com", PASSWORD), "192.0.2.1");
        login(body("c@example.com", PASSWORD), "192.0.2.2, 198.51.100.7");
        login(body("d@example.com", PASSWORD), "192.0.2.200, 192.0.2.3, 198.51.100.7");

        assertThat(failureCount("SOURCE", LOCAL)).as("0개, 1개").isEqualTo(2);
        assertThat(failureCount("SOURCE", "192.0.2.2")).as("2개").isEqualTo(1);
        assertThat(failureCount("SOURCE", "192.0.2.3")).as("3개").isEqualTo(1);
        assertThat(failureCount("SOURCE", "192.0.2.200")).as("클라이언트가 보낸 앞부분").isNull();
    }

    @Test
    @DisplayName("IPv6 출처는 /64로 묶어 센다")
    void groupsIpv6Source() throws Exception {
        login(body("a@example.com", PASSWORD), "2001:db8:1:2::1, 198.51.100.7");
        login(body("b@example.com", PASSWORD), "2001:db8:1:2:ffff::2, 198.51.100.7");

        assertThat(failureCount("SOURCE", "2001:db8:1:2:0:0:0:0/64")).isEqualTo(2);
    }

    @Test
    @DisplayName("문자열이 아니거나 빠진 값, 이메일 형식이 아닌 값은 400이고 실패로 세지 않는다")
    void rejectsInvalidBody() throws Exception {
        for (String invalid : List.of(
                "{\"email\": 1, \"password\": \"x\"}",
                "{\"email\": \"" + EMAIL + "\", \"password\": 1}",
                "{\"email\": \"" + EMAIL + "\"}",
                "{\"password\": \"x\"}",
                "{\"email\": \"not-an-email\", \"password\": \"x\"}",
                "not json")) {
            assertError(send(ORIGIN, invalid, null), 400, "VALIDATION_FAILED");
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_throttles", Integer.class)).isZero();
    }

    @Test
    @DisplayName("Origin이 없거나 허용한 출처가 아니면 403이고 실패로 세지 않는다")
    void verifiesOrigin() throws Exception {
        assertError(send(null, body(EMAIL, PASSWORD), null), 403, "FORBIDDEN");
        assertError(send("http://evil.test", body(EMAIL, PASSWORD), null), 403, "FORBIDDEN");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM login_throttles", Integer.class)).isZero();
    }

    /**
     * 근거: plasurf-docs design/api/authentication.md "이메일과 비밀번호로 로그인"(성공 200).
     * 가설: 로그인이 계정 행을 FOR SHARE로 잡으면 게시글 작성 같은 쓰기(MemberLocks.lockAccount)를 기다리는 동안 로그인 자리 4개를 모두 쥐어,
     * 다른 출처의 다른 계정까지 429를 받는다.
     * 확인: FOR SHARE에서 X는 5초 안에 하나도 끝나지 않고 Y는 2초 뒤 429 (2026-12-20)
     */
    @Test
    @DisplayName("계정을 잠근 다른 쓰기가 끝나지 않아도 그 계정의 로그인 4개가 끝나고, 다른 출처의 다른 계정도 로그인된다")
    void doesNotWaitForOtherWrites() throws Exception {
        UUID x = insertMember(EMAIL, "ACTIVE", PASSWORD);
        insertProfile(x);
        insertProfile(insertMember("other@example.com", "ACTIVE", PASSWORD));
        List<Integer> xStatuses = new ArrayList<>();
        AtomicInteger yStatus = new AtomicInteger();
        // 잠금 SQL을 여기에 베끼지 않고 운영 코드의 lockAccount를 부른다. 그 잠금이 로그인을 막는 세기로 바뀌어도 실패한다(PR #93 자동 리뷰 1회차).
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            memberLocks.lockAccount(x);
            List<CompletableFuture<Integer>> logins = IntStream.range(0, 4)
                    .mapToObj(i -> statusWithin5Seconds(loginRequest(body(EMAIL, PASSWORD))))
                    .toList();
            logins.forEach(login -> xStatuses.add(login.join()));
            yStatus.set(statusWithin5Seconds(loginRequest(body("other@example.com", PASSWORD), "203.0.113.9, 10.0.0.1")).join());
        });

        assertSoftly(softly -> {
            softly.assertThat(xStatuses).as("잠긴 계정 X의 로그인(-1은 5초 안에 끝나지 않음)").containsExactly(200, 200, 200, 200);
            softly.assertThat(yStatus.get()).as("다른 출처의 계정 Y 로그인").isEqualTo(200);
        });
    }

    /** 응답 상태. 5초 안에 끝나지 않으면 -1 */
    private CompletableFuture<Integer> statusWithin5Seconds(HttpRequest request) {
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(HttpResponse::statusCode)
                .completeOnTimeout(-1, 5, TimeUnit.SECONDS);
    }

    /**
     * 비밀번호 재설정과 겹친 로그인. 재설정은 계정 행을 FOR UPDATE로 잠그고 계정의 열린 세션을 폐기한다(PasswordResetService).
     * 로그인이 계정 행을 잠그지 않으면, 옛 비밀번호 검증과 세션 INSERT 사이에 재설정이 커밋될 때 그 세션이 폐기 대상에서 빠져 살아남는다
     * (PR #91 자동 리뷰 1회차). 근거: plasurf-docs design/authentication.md "비밀번호 설정과 재설정"(모든 기존 회원 세션 폐기)
     */
    @Nested
    @DisplayName("비밀번호 재설정과 겹치면")
    class WithPasswordReset {

        private static final String NEW_PASSWORD = "brand new password 42";

        /** 재설정이 계정 행을 잠근 채 링크 잠금에서 멈춰 있는 동안 로그인이 들어온다. */
        @Test
        @DisplayName("재설정이 먼저 계정을 잠그면 로그인은 기다렸다가 새 해시로 검증해 옛 비밀번호는 401이고 세션을 만들지 않는다")
        void resetFirst() throws Exception {
            UUID account = insertMember(EMAIL, "ACTIVE", PASSWORD);
            insertProfile(account);
            LinkToken link = insertLink(account);
            CompletableFuture<HttpResponse<String>> reset;
            CompletableFuture<HttpResponse<String>> login;
            try (HeldLock lock = HeldLock.on("SELECT id FROM email_verifications FOR UPDATE")) {
                reset = resetAsync(link);
                lock.awaitWaiters(1);
                login = http.sendAsync(loginRequest(body(EMAIL, PASSWORD)), HttpResponse.BodyHandlers.ofString());
                lock.awaitWaiters(2);
            }

            assertThat(reset.get(10, TimeUnit.SECONDS).statusCode()).as("재설정").isEqualTo(204);
            assertError(login.get(10, TimeUnit.SECONDS), 401, "INVALID_CREDENTIALS");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM member_sessions WHERE account_id = ?", Integer.class, account)).isZero();
        }

        /** 로그인이 옛 비밀번호를 검증하는 도중(Argon2id)에 재설정이 들어온다. */
        @Test
        @DisplayName("로그인이 먼저 계정을 잠그면 재설정은 기다렸다가 그 로그인이 만든 세션도 PASSWORD_RESET으로 폐기한다")
        void loginFirst() throws Exception {
            UUID account = insertMember(EMAIL, "ACTIVE", PASSWORD);
            insertProfile(account);
            LinkToken link = insertLink(account);
            CountDownLatch verifying = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            doAnswer(invocation -> {
                verifying.countDown();
                release.await(10, TimeUnit.SECONDS);
                return invocation.callRealMethod();
            }).when(passwordHasher).matches(any(), any());

            CompletableFuture<HttpResponse<String>> login = http.sendAsync(loginRequest(body(EMAIL, PASSWORD)), HttpResponse.BodyHandlers.ofString());
            assertThat(verifying.await(10, TimeUnit.SECONDS)).as("로그인이 비밀번호 검증에 들어갔다").isTrue();
            CompletableFuture<HttpResponse<String>> reset = resetAsync(link);
            try {
                awaitBlockedRequests(1);
            } finally {
                release.countDown();
            }

            HttpResponse<String> signedIn = login.get(10, TimeUnit.SECONDS);
            assertThat(signedIn.statusCode()).as("옛 비밀번호 로그인").isEqualTo(200);
            assertThat(reset.get(10, TimeUnit.SECONDS).statusCode()).as("재설정").isEqualTo(204);
            assertThat(jdbc.queryForList("SELECT revoke_reason FROM member_sessions WHERE account_id = ?", String.class, account))
                    .containsExactly("PASSWORD_RESET");
            assertThat(jdbc.queryForList("SELECT t.status FROM member_refresh_tokens t JOIN member_sessions s ON s.id = t.session_id "
                    + "WHERE s.account_id = ?", String.class, account)).containsExactly("REVOKED");
            assertThat(meStatus(json.readTree(signedIn.body()).get("accessToken").asString())).as("로그인으로 받은 토큰").isEqualTo(401);
        }

        private CompletableFuture<HttpResponse<String>> resetAsync(LinkToken link) {
            return http.sendAsync(HttpRequest.newBuilder(URI.create("http://" + LOCAL + ":" + port + "/api/v1/auth/password-resets"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"" + link.value() + "\",\"password\":\"" + NEW_PASSWORD + "\"}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
        }

        /** 1분 전에 활성화돼 30분 유효한 재설정 링크. 발급 API가 아직 없어 직접 넣는다(PasswordResetTest와 같다). */
        private LinkToken insertLink(UUID account) {
            LinkToken token = LinkToken.generate(UUID.randomUUID());
            Instant issuedAt = NOW.minus(Duration.ofMinutes(1));
            jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, secret_digest, send_status, "
                            + "send_deadline_at, accepted_at, issued_at, expires_at) VALUES (?, 'PASSWORD_RESET', 'ACCOUNT', ?, ?, ?, 'ACCEPTED', ?, ?, ?, ?)",
                    token.verificationId(), account, EMAIL, linkDigester.digest(token), ts(issuedAt), ts(issuedAt), ts(issuedAt),
                    ts(NOW.plus(Duration.ofMinutes(30))));
            return token;
        }

        /** 다른 연결의 잠금을 기다리는 요청이 count개가 될 때까지 기다린다. 5초 안에 안 되면 실패한다(HeldLock.awaitWaiters와 같은 방식). */
        private void awaitBlockedRequests(int count) throws InterruptedException {
            JdbcTemplate observer = PostgresTestDatabase.migrateJdbc();
            for (int i = 0; i < 100; i++) {
                Integer blocked = observer.queryForObject(
                        "SELECT count(*) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid)) > 0", Integer.class);
                if (blocked >= count) {
                    return;
                }
                Thread.sleep(50);
            }
            throw new AssertionError("요청 " + count + "개가 잠금을 기다리지 않았다");
        }
    }

    private HttpResponse<String> login(String body) throws Exception {
        return send(ORIGIN, body, null);
    }

    private HttpResponse<String> login(String body, String forwardedFor) throws Exception {
        return send(ORIGIN, body, forwardedFor);
    }

    private HttpRequest loginRequest(String body, String forwardedFor) {
        return HttpRequest.newBuilder(loginRequest(body), (name, value) -> true).header("X-Forwarded-For", forwardedFor).build();
    }

    private HttpRequest loginRequest(String body) {
        return HttpRequest.newBuilder(URI.create("http://" + LOCAL + ":" + port + "/api/v1/auth/session"))
                .header("Content-Type", "application/json").header("Origin", ORIGIN)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private HttpResponse<String> send(String origin, String body, String forwardedFor) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://" + LOCAL + ":" + port + "/api/v1/auth/session"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (origin != null) {
            builder.header("Origin", origin);
        }
        if (forwardedFor != null) {
            builder.header("X-Forwarded-For", forwardedFor);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private int meStatus(String accessToken) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://" + LOCAL + ":" + port + "/api/v1/me/account"))
                .header("Authorization", "Bearer " + accessToken).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static String body(String email, String password) {
        return "{\"email\": \"" + email + "\", \"password\": \"" + password + "\"}";
    }

    /** Set-Cookie 하나에서 이름=값과 Expires를 뺀 속성. Expires는 고정 Clock이 아니라 시스템 시각으로 계산된다. */
    private static List<String> cookieAttributes(HttpResponse<String> res, String name) {
        List<String> cookies = res.headers().allValues("Set-Cookie");
        assertThat(cookies.size()).as("Set-Cookie 수").isEqualTo(1);
        assertThat(cookies.getFirst().startsWith(name + "=")).as("쿠키 이름").isTrue();
        return Arrays.stream(cookies.getFirst().split("; ")).skip(1).filter(part -> !part.startsWith("Expires=")).toList();
    }

    /** 실패 응답에는 Set-Cookie가 없다. 본문은 code만 본다. */
    private void assertError(HttpResponse<String> res, int status, String code) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        assertThat(json.readTree(res.body()).get("code").asString()).as("오류 코드").isEqualTo(code);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(res.headers().allValues("Set-Cookie").size()).as("실패 응답에 Set-Cookie 없음").isZero();
    }

    /** 집계 행의 failure_count. 행이 없으면 null. 키는 앱과 같은 HMAC으로 만든다. */
    private Integer failureCount(String scopeType, String value) {
        List<Integer> counts = jdbc.queryForList("SELECT failure_count FROM login_throttles WHERE realm = 'MEMBER' AND scope_type = ? AND scope_key = ?",
                Integer.class, scopeType, digester.digest(value));
        return counts.isEmpty() ? null : counts.getFirst();
    }

    /** @param password null이면 비밀번호가 없는 계정(소셜 가입) */
    private UUID insertMember(String email, String status, String password) {
        UUID id = UUID.randomUUID();
        boolean active = status.equals("ACTIVE");
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, withdrawal_requested_at, purge_after, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                id, email, ts(NOW), status, active ? null : ts(NOW), active ? null : ts(NOW.plus(Duration.ofDays(30))), ts(NOW), ts(NOW));
        if (password != null) {
            jdbc.update("INSERT INTO password_credentials (account_id, password_hash, created_at, updated_at) VALUES (?, ?, ?, ?)",
                    id, passwordHasher.hash(password), ts(NOW), ts(NOW));
        }
        return id;
    }

    private UUID insertProfile(UUID account) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', true, ?, 'PUBLIC', ?, ?)", id, account, "u" + id.toString().substring(0, 8), ts(NOW), ts(NOW));
        return id;
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM login_throttles");
        jdbc.update("DELETE FROM member_refresh_tokens");
        jdbc.update("DELETE FROM member_sessions");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM password_credentials");
        jdbc.update("DELETE FROM accounts");
    }
}
