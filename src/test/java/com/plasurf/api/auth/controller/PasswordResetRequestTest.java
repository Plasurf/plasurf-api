package com.plasurf.api.auth.controller;

import static com.plasurf.api.social.controller.SocialFixture.ts;
import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.auth.controller.ProfileDeletionChallengeTest.ScriptedSender;
import com.plasurf.api.auth.entity.SourceAddress;
import com.plasurf.api.auth.service.MemberLoginService;
import com.plasurf.api.auth.service.OAuthAddresses;
import com.plasurf.api.auth.service.PasswordResetLinkQueue;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.infra.mail.EmailCodePurpose;
import com.plasurf.api.infra.mail.EmailSendResult;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.Counters;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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

/**
 * 재설정 링크 요청부터 새 비밀번호로 로그인까지 실제 서버와 DB로 확인한다. 한도 수치는 PasswordResetThrottleTest가 본다.
 * 응답 뒤에 처리하므로 처리기가 빌 때까지 기다린 뒤 확인한다.
 * 기준: plasurf-docs design/api/authentication.md "비밀번호 설정 링크 요청", design/authentication.md "비밀번호 설정과 재설정",
 *       "이메일 확인과 발송" 3, 4
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class, ProfileDeletionChallengeTest.SenderBeans.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("비밀번호 재설정 링크 요청")
class PasswordResetRequestTest {

    private static final String PATH = "/auth/password-reset-requests";
    private static final String NEW_PASSWORD = "new password 5678";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    FixedTestClock.Adjustable clock;

    @Autowired
    ScriptedSender sender;

    @Autowired
    MeterRegistry meters;

    @Autowired
    PasswordResetLinkQueue queue;

    @Autowired
    OAuthAddresses addresses;

    @Autowired
    MemberLoginService memberLoginService;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private SocialFixture f;
    private UUID account;
    private String email;
    /** holdNextSend로 세운 발송이 시작됐는지 알리는 latch */
    private CountDownLatch held;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        clear();
        account = f.account("ACTIVE");
        f.profile(account, "PUBLIC");
        email = account + "@example.com";
    }

    @AfterEach
    void clear() {
        // 앞 테스트의 작업이 남아 있으면 다음 테스트의 행을 건드린다.
        await(queue::isIdle);
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM login_throttles");
        owner.update("DELETE FROM password_reset_requests");
        jdbc.update("DELETE FROM password_credentials");
        f.clear();
        sender.reset();
        clock.reset();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"활성", "탈퇴 예약", "소셜 전용"})
    @DisplayName("202 본문 없이 응답하고, 메일의 링크로 새 비밀번호를 설정해 로그인까지 이어진다. 이메일, 토큰, 링크는 로그에 없다")
    void resetsThroughMail(String kind, CapturedOutput output) throws Exception {
        if (kind.equals("탈퇴 예약")) {
            scheduleWithdrawal(NOW.plus(Duration.ofDays(30)));
        }
        if (!kind.equals("소셜 전용")) {
            jdbc.update("INSERT INTO password_credentials (account_id, password_hash, created_at, updated_at) VALUES (?, 'x', ?, ?)",
                    account, ts(NOW), ts(NOW));
        }
        LogCheck logs = LogCheck.fromNow(output);

        HttpResponse<String> res = requestAndWait(" " + email.toUpperCase() + " ");

        assertThat(res.statusCode()).isEqualTo(202);
        assertThat(res.body()).isEmpty();
        f.assertNoStore(res);
        assertThat(sender.sent).hasSize(1);
        ScriptedSender.Sent sent = sender.sent.getFirst();
        assertThat(sent.purpose()).isEqualTo(EmailCodePurpose.PASSWORD_RESET);
        assertThat(sent.email()).isEqualTo(email);
        assertThat(sent.code()).startsWith(addresses.webBaseUrl() + "/password/reset#token=");
        String token = token(0);
        assertThat(jdbc.queryForMap("SELECT * FROM email_verifications")).containsEntry("purpose", "PASSWORD_RESET")
                .containsEntry("target_type", "ACCOUNT").containsEntry("target_id", account).containsEntry("email", email)
                .containsEntry("session_id", null).containsEntry("send_status", "ACCEPTED").containsEntry("issued_at", ts(NOW))
                .containsEntry("expires_at", ts(NOW.plus(Duration.ofMinutes(30))));
        assertThat(validate(token)).isEqualTo(200);
        assertThat(f.send("POST", "/auth/password-resets", null, "{\"token\":\"" + token + "\",\"password\":\"" + NEW_PASSWORD + "\"}")
                .statusCode()).isEqualTo(204);
        Object login = memberLoginService.login(email, NEW_PASSWORD, new SourceAddress("203.0.113.1"));
        assertThat(login).isInstanceOf(kind.equals("탈퇴 예약")
                ? MemberLoginService.RecoveryRequired.class : MemberLoginService.SignedIn.class);
        logs.lacks("이메일", email).lacks("토큰", token).lacks("링크", "#token=");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"없는 이메일", "마감이 지난 예약", "한도 초과", "발송 실패", "접수 미확인", "발송 예외"})
    @DisplayName("보내지 못해도 202이고 쓸 수 있는 링크가 생기지 않으며, 이메일과 링크는 로그에 없다")
    void acceptsWithoutLink(String reason, CapturedOutput output) throws Exception {
        String target = email;
        switch (reason) {
            case "없는 이메일" -> target = "nobody@example.com";
            case "마감이 지난 예약" -> scheduleWithdrawal(NOW);
            case "한도 초과" -> {
                for (int i = 0; i < 3; i++) {
                    requestAndWait(email);
                }
                sender.reset();
                jdbc.update("DELETE FROM email_verifications");
            }
            case "발송 실패" -> sender.result = EmailSendResult.FAILED;
            case "접수 미확인" -> sender.result = EmailSendResult.UNCONFIRMED;
            default -> sender.duringNextSend.set(() -> {
                throw new IllegalStateException(email);
            });
        }
        LogCheck logs = LogCheck.fromNow(output);

        HttpResponse<String> res = requestAndWait(target);

        assertThat(res.statusCode()).isEqualTo(202);
        assertThat(res.body()).isEmpty();
        assertThat(count("SELECT count(*) FROM email_verifications WHERE issued_at IS NOT NULL")).isZero();
        if (reason.equals("없는 이메일") || reason.equals("마감이 지난 예약") || reason.equals("한도 초과")) {
            assertThat(sender.sent).isEmpty();
            assertThat(count("SELECT count(*) FROM email_verifications")).isZero();
        }
        logs.lacks("이메일", target).lacks("링크", "#token=");
    }

    @Test
    @DisplayName("한도를 넘긴 요청도 202이고, 그 요청만 메일 한도 초과로 센다. 없는 이메일도 같다")
    void countsRateLimited() throws Exception {
        for (String address : new String[] {email, "nobody@example.com"}) {
            double before = rateLimited();
            for (int i = 0; i < 3; i++) {
                assertThat(requestAndWait(address).statusCode()).isEqualTo(202);
            }
            assertThat(rateLimited()).as("한도까지").isEqualTo(before);

            assertThat(requestAndWait(address).statusCode()).isEqualTo(202);

            assertThat(rateLimited()).as("한도 다음").isEqualTo(before + 1);
        }
        assertThat(sender.sent).hasSize(3);
    }

    @Test
    @DisplayName("접속 출처는 X-Forwarded-For 끝에서 두 번째 값으로 센다")
    void countsBySource() throws Exception {
        for (String client : new String[] {"198.51.100.1", "198.51.100.1", "198.51.100.2"}) {
            HttpRequest request = HttpRequest
                    .newBuilder(URI.create("http://localhost:" + port + "/api/v1" + PATH))
                    .header("Content-Type", "application/json")
                    .header("X-Forwarded-For", "192.0.2.9, " + client + ", 10.0.0.1")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"nobody@example.com\"}"))
                    .build();
            try (var http = HttpClient.newHttpClient()) {
                assertThat(http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(202);
            }
        }
        await(queue::isIdle);

        assertThat(owner.queryForList("SELECT count(*) FROM password_reset_requests WHERE scope_type = 'SOURCE' "
                + "GROUP BY scope_key ORDER BY 1", Integer.class)).containsExactly(1, 2);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"{}", "{\"email\":null}", "{\"email\":\" \"}", "{\"email\":\"not-an-email\"}"})
    @DisplayName("이메일 형식이 틀리면 400 VALIDATION_FAILED이고 세지 않는다")
    void rejectsMalformed(String body) throws Exception {
        f.assertError(f.send("POST", PATH, null, body), 400, "VALIDATION_FAILED");
        assertThat(count("SELECT count(*) FROM email_verifications")).isZero();
        assertThat(owner.queryForObject("SELECT count(*) FROM password_reset_requests", Integer.class)).isZero();
    }

    @Test
    @DisplayName("메일 발송이 멈춰 있어도 202가 먼저 나간다")
    void respondsBeforeDelivery() throws Exception {
        CountDownLatch release = holdNextSend();

        // 발송을 기다려 응답했다면 발송 제한 시간이 지나 UNKNOWN으로 기록돼 있다.
        assertThat(request(email).statusCode()).isEqualTo(202);

        awaitHeld();
        assertThat(jdbc.queryForObject("SELECT send_status FROM email_verifications", String.class)).isEqualTo("PENDING");
        release.countDown();
    }

    @Test
    @DisplayName("처리기의 대기열이 차 있어도 202이고 그 요청만 버린다")
    void acceptsWhenQueueFull(CapturedOutput output) throws Exception {
        LogCheck logs = LogCheck.fromNow(output);
        // 처리 스레드 2개를 DB 잠금에 세운다. 발송에서 세우면 발송 제한 시간이 지나 풀린다.
        try (HeldLock lock = HeldLock.on("LOCK TABLE password_reset_requests IN SHARE ROW EXCLUSIVE MODE")) {
            request(email);
            request(email);
            lock.awaitWaiters(2);
            for (int i = 0; i < 200; i++) {
                request("queued" + i + "@example.com");
            }
            logs.hasLines(0, "WARN", "버렸다");

            assertThat(request("dropped@example.com").statusCode()).isEqualTo(202);

            logs.hasLines(1, "WARN", "버렸다").lacks("이메일", "dropped@example.com");
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"ACCEPTED", "FAILED", "UNCONFIRMED"})
    @DisplayName("새 링크가 활성화되면 이전 링크는 404이고, 새 발송이 접수되지 않으면 이전 링크를 계속 쓴다")
    void replacesOnlyWhenAccepted(EmailSendResult second) throws Exception {
        requestAndWait(email);
        sender.result = second;

        requestAndWait(email);

        boolean accepted = second == EmailSendResult.ACCEPTED;
        assertThat(validate(token(0))).isEqualTo(accepted ? 404 : 200);
        assertThat(validate(token(1))).isEqualTo(accepted ? 200 : 404);
    }

    @Test
    @DisplayName("늦게 끝난 이전 요청은 나중 요청의 링크를 덮지 않는다")
    void lateResultDoesNotOverwrite() throws Exception {
        CountDownLatch release = holdNextSend();
        request(email);
        awaitHeld();
        request(email);
        await(() -> count("SELECT count(*) FROM email_verifications WHERE issued_at IS NOT NULL") == 1);

        release.countDown();
        await(queue::isIdle);

        assertThat(validate(token(0))).isEqualTo(404);
        assertThat(validate(token(1))).isEqualTo(200);
        assertThat(count("SELECT count(*) FROM email_verifications WHERE send_status = 'ACCEPTED'")).isEqualTo(2);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"마감 지남", "이메일 변경"})
    @DisplayName("발송하는 동안 복구 마감이 지나거나 등록 이메일이 바뀌면 활성화하지 않는다")
    void rechecksBeforeActivation(String change) throws Exception {
        scheduleWithdrawal(NOW.plusSeconds(60));
        sender.duringNextSend.set(() -> {
            if (change.equals("마감 지남")) {
                clock.set(NOW.plusSeconds(60));
            } else {
                owner.update("UPDATE accounts SET email = ? WHERE id = ?", "changed@example.com", account);
            }
        });

        requestAndWait(email);

        assertThat(jdbc.queryForMap("SELECT send_status, issued_at, expires_at FROM email_verifications"))
                .containsEntry("send_status", "ACCEPTED").containsEntry("issued_at", null).containsEntry("expires_at", null);
    }

    @Test
    @DisplayName("발송 대상 확인은 계정 잠금을 얻은 뒤의 시각으로 마감을 본다. 기다리는 동안 마감이 지나면 메일을 보내지 않는다")
    void registrationReadsClockAfterAccountLock() throws Exception {
        scheduleWithdrawal(NOW.plusSeconds(60));

        try (HeldLock lock = HeldLock.on("SELECT id FROM accounts WHERE id = ? FOR UPDATE", account)) {
            request(email);
            lock.awaitWaiters(1);
            clock.set(NOW.plusSeconds(60));
        }
        await(queue::isIdle);

        assertThat(sender.sent).isEmpty();
        assertThat(count("SELECT count(*) FROM email_verifications")).isZero();
    }

    @Test
    @DisplayName("활성화는 계정 잠금을 기다리고, 잠금을 얻은 뒤의 시각으로 마감을 본다")
    void activationWaitsForAccountLock() throws Exception {
        scheduleWithdrawal(NOW.plusSeconds(60));
        CountDownLatch release = holdNextSend();
        request(email);
        awaitHeld();

        try (HeldLock lock = HeldLock.on("SELECT id FROM accounts WHERE id = ? FOR NO KEY UPDATE", account)) {
            release.countDown();
            lock.awaitWaiters(1);
            clock.set(NOW.plusSeconds(60));
        }
        await(queue::isIdle);

        assertThat(count("SELECT count(*) FROM email_verifications WHERE issued_at IS NOT NULL")).isZero();
    }

    @Test
    @DisplayName("탈퇴 예약 계정의 링크는 복구 마감이 30분보다 이르면 그때 만료한다")
    void capsExpiryAtPurge() throws Exception {
        scheduleWithdrawal(NOW.plus(Duration.ofMinutes(10)));

        requestAndWait(email);

        assertThat(jdbc.queryForObject("SELECT expires_at FROM email_verifications", Timestamp.class))
                .isEqualTo(ts(NOW.plus(Duration.ofMinutes(10))));
    }

    // ---- 요청, 대기, 데이터

    private HttpResponse<String> request(String address) throws Exception {
        return f.send("POST", PATH, null, "{\"email\":\"" + address + "\"}");
    }

    private HttpResponse<String> requestAndWait(String address) throws Exception {
        HttpResponse<String> res = request(address);
        await(queue::isIdle);
        return res;
    }

    private String token(int mail) {
        String link = sender.sent.get(mail).code();
        return link.substring(link.indexOf('=') + 1);
    }

    private int validate(String token) throws Exception {
        return f.send("POST", "/auth/link-validations", null, "{\"token\":\"" + token + "\"}").statusCode();
    }

    /** 다음 발송 한 번을 돌려준 latch가 열릴 때까지 세운다. 그 발송은 request를 부른 뒤 awaitHeld로 기다린다. */
    private CountDownLatch holdNextSend() {
        CountDownLatch release = new CountDownLatch(1);
        held = new CountDownLatch(1);
        CountDownLatch entered = held;
        sender.duringNextSend.set(() -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        return release;
    }

    private void awaitHeld() throws InterruptedException {
        assertThat(held.await(10, TimeUnit.SECONDS)).as("발송이 시작되지 않았다").isTrue();
    }

    /** 조건이 될 때까지 확인한다. 10초 안에 안 되면 실패한다. */
    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("응답 뒤 작업이 제한 시간 안에 끝나지 않았다").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private void scheduleWithdrawal(Instant purgeAfter) {
        owner.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = ?, purge_after = ? WHERE id = ?",
                ts(NOW), ts(purgeAfter), account);
    }

    private double rateLimited() {
        return Counters.value(meters, "plasurf.mail.rate_limited", "realm", "MEMBER", "purpose", "PASSWORD_RESET");
    }
}
