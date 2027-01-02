package com.plasurf.api.auth.controller;

import static com.plasurf.api.social.controller.SocialFixture.ts;
import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import com.plasurf.api.auth.controller.ProfileDeletionChallengeTest.ScriptedSender;
import com.plasurf.api.auth.service.MemberSessionService;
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
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 계정 탈퇴 예약 코드 발송을 실제 서버와 DB로 확인한다. 발송 공통 흐름(EmailCodeIssuer)의 세부 경우는 ProfileDeletionChallengeTest가 본다.
 * 기준: plasurf-docs design/api/openapi/member/account-recovery.yaml sendWithdrawalCode, design/api/authentication.md "계정 탈퇴 예약 코드 발송",
 *       design/authentication.md "이메일 확인과 발송", design/data-model.md email_verifications, policies/product-policy.md "이메일 본인 확인"
 * 주의: 설정 클래스, import 목록, transaction 필드 이름을 ProfileDeletionChallengeTest와 같게 두고 @Nested를 쓰지 않는다. @Nested에서는 classes가
 *       두 번 들어가 다른 설정이 된다. 다르면 Spring 컨텍스트와 연결 풀이 하나 더 생긴다(support/FixedTestClock).
 */
@SpringBootTest(classes = ProfileDeletionChallengeTest.SenderBeans.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class, ProfileDeletionChallengeTest.SenderBeans.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("계정 탈퇴 예약 코드 발송")
class WithdrawalChallengeTest {

    private static final String PATH = "/me/account/withdrawal/email-challenges";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    MemberSessionService memberSessionService;

    @Autowired
    FixedTestClock.Adjustable clock;

    @Autowired
    ScriptedSender sender;

    // 활성화 트랜잭션만 실패시키려고 감싼다. 다른 호출은 진짜로 실행된다.
    @MockitoSpyBean
    TransactionTemplate transaction;

    private SocialFixture f;
    private UUID account;
    private UUID me;
    private UUID session;

    @Autowired
    MeterRegistry meters;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        clear();
        account = f.account("ACTIVE");
        me = f.profile(account, "PUBLIC");
        session = session(account);
    }

    @AfterEach
    void clear() {
        jdbc.update("DELETE FROM email_verifications");
        f.clear();
        sender.reset();
        clock.reset();
    }

    @Test
    @DisplayName("201 { challengeId, expiresAt }이고, 등록 이메일로 보낸 코드가 계정과 현재 세션에 묶인다. 코드와 이메일은 로그에 남지 않는다")
    void sendsCode(CapturedOutput output) throws Exception {
        LogCheck logs = LogCheck.fromNow(output);

        HttpResponse<String> res = send(session);

        assertThat(res.statusCode()).isEqualTo(201);
        f.assertNoStore(res);
        JsonNode body = f.body(res);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("challengeId", "expiresAt");
        assertThat(Instant.parse(body.get("expiresAt").asString())).isEqualTo(NOW.plus(Duration.ofMinutes(10)));
        String email = account + "@example.com";
        assertThat(sender.sent).hasSize(1);
        ScriptedSender.Sent sent = sender.sent.getFirst();
        assertThat(sent.purpose()).isEqualTo(EmailCodePurpose.WITHDRAWAL_REQUEST);
        assertThat(sent.email()).isEqualTo(email);
        assertThat(jdbc.queryForMap("SELECT * FROM email_verifications")).containsEntry("id", UUID.fromString(body.get("challengeId").asString()))
                .containsEntry("purpose", "WITHDRAWAL_REQUEST").containsEntry("target_type", "ACCOUNT").containsEntry("target_id", account)
                .containsEntry("session_id", session).containsEntry("email", email).containsEntry("send_status", "ACCEPTED")
                .containsEntry("issued_at", ts(NOW)).containsEntry("expires_at", ts(NOW.plus(Duration.ofMinutes(10))))
                .containsEntry("consumed_at", null);
        logs.lacksCode("코드", sent.code()).lacks("이메일", email);
    }

    @Test
    @DisplayName("토큰이 없으면 401, 세션이 로그아웃, 만료, 다른 계정이면 401, 토큰 프로필이 지워졌으면 409이고 메일을 보내지 않는다")
    void rejects() throws Exception {
        UUID expired = session(account);
        jdbc.update("UPDATE member_sessions SET idle_expires_at = ? WHERE id = ?", ts(NOW), expired);
        UUID loggedOut = session(account);
        memberSessionService.logoutSession(loggedOut);

        f.assertError(f.send("POST", PATH, null, null), 401, "AUTHENTICATION_REQUIRED");
        for (UUID unusable : List.of(expired, loggedOut, session(f.account("ACTIVE")))) {
            f.assertError(send(unusable), 401, "SESSION_UNAVAILABLE");
        }
        f.deleteProfile(me);
        f.assertError(send(session), 409, "PROFILE_UNAVAILABLE");

        assertThat(rowCount()).isZero();
        assertThat(sender.sent).isEmpty();
    }

    @Test
    @DisplayName("새 코드는 같은 세션의 이전 탈퇴 코드만 무효로 만들고, 다른 세션의 코드와 프로필 삭제 코드는 그대로 둔다")
    void replacesOnlySameSession() throws Exception {
        UUID otherSession = challengeId(send(session(account)));
        UUID deletion = challengeId(f.send("POST", "/me/profiles/" + me + "/deletion/email-challenges", bearer(session), null));
        UUID first = challengeId(send(session));

        UUID second = challengeId(send(session));

        assertThat(jdbc.queryForObject("SELECT invalidated_at = ? FROM email_verifications WHERE id = ?", Boolean.class, ts(NOW), first)).isTrue();
        assertThat(List.of(second, otherSession, deletion)).allMatch(this::active);
    }

    /** 기준: design/authentication.md "이메일 확인과 발송" 4 (늦게 도착한 발급 결과가 더 최근의 활성 코드를 덮어쓰지 않게 한다) */
    @Test
    @DisplayName("먼저 요청한 발송이 늦게 끝나면 503이고 나중에 요청한 코드가 유효하다")
    void lateResult() throws Exception {
        FutureTask<HttpResponse<String>> later = new FutureTask<>(() -> send(session));
        sender.duringNextSend.set(later);

        HttpResponse<String> late = send(session);

        f.assertError(late, 503, "EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE");
        assertThat(active(challengeId(later.get(10, TimeUnit.SECONDS)))).isTrue();
        // 발송 시간 초과로 난 503이 아니라, 접수됐지만 활성화하지 않은 것이다.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM email_verifications WHERE issued_at IS NULL AND accepted_at IS NOT NULL",
                Integer.class)).isEqualTo(1);
    }

    /** 기준: design/api/README.md "이메일 코드 오류" (사용 중인 코드는 원래 만료 시각까지 유효) */
    @ParameterizedTest(name = "{0}")
    @CsvSource({"발송 실패, FAILED", "접수 미확인, UNKNOWN", "활성화 실패, ACCEPTED"})
    @DisplayName("발송이나 활성화를 확인하지 못하면 503이고 쓰던 코드는 그대로다")
    void deliveryUnavailable(String reason, String sendStatus) throws Exception {
        UUID inUse = challengeId(send(session));
        switch (reason) {
            case "발송 실패" -> sender.result = EmailSendResult.FAILED;
            case "접수 미확인" -> sender.result = EmailSendResult.UNCONFIRMED;
            // execute는 등록, 결과 기록(executeWithoutResult가 부른다), 활성화 순서로 불린다. 세 번째만 실패시킨다.
            default -> doCallRealMethod().doCallRealMethod().doThrow(new CannotCreateTransactionException("DB 연결 실패 흉내"))
                    .when(transaction).execute(any());
        }

        f.assertError(send(session), 503, "EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE");

        assertThat(jdbc.queryForMap("SELECT send_status, issued_at FROM email_verifications WHERE id <> ?", inUse))
                .containsEntry("send_status", sendStatus).containsEntry("issued_at", null);
        assertThat(active(inUse)).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"로그아웃", "탈퇴 예약"})
    @DisplayName("발송하는 동안 로그아웃했거나 탈퇴가 예약되면 활성화하지 않고 401, 접수 기록은 남는다")
    void changedWhileSending(String change) throws Exception {
        sender.duringNextSend.set(() -> {
            if (change.equals("로그아웃")) {
                memberSessionService.logoutSession(session);
            } else {
                jdbc.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = ?, purge_after = ? WHERE id = ?",
                        ts(NOW), ts(NOW.plus(Duration.ofDays(30))), account);
            }
        });

        f.assertError(send(session), 401, "SESSION_UNAVAILABLE");

        assertThat(jdbc.queryForMap("SELECT send_status, issued_at FROM email_verifications"))
                .containsEntry("send_status", "ACCEPTED").containsEntry("issued_at", null);
    }

    @Test
    @DisplayName("계정마다 직전 10분에 5건까지 보낸다. 세션을 바꿔도 합산하고, 여섯 번째는 429와 Retry-After다. 첫 접수가 정확히 10분 전이 되면 다시 보낸다")
    void limited() throws Exception {
        for (int i = 0; i < 5; i++) {
            challengeId(send(i % 2 == 0 ? session : session(account)));
            clock.set(clock.instant().plusSeconds(60));
        }
        double rateLimited = rateLimited();

        HttpResponse<String> res = send(session);

        assertThat(rateLimited()).isEqualTo(rateLimited + 1);
        f.assertError(res, 429, "EMAIL_CHALLENGE_RATE_LIMITED");
        assertThat(res.headers().firstValue("Retry-After")).hasValue("300");
        assertThat(sender.sent).hasSize(5);
        clock.set(NOW.plus(Duration.ofMinutes(10)));
        assertThat(send(session).statusCode()).isEqualTo(201);
    }

    @Test
    @DisplayName("가입과 프로필 삭제 코드, 다른 계정의 탈퇴 코드는 세지 않고, 프로필 삭제 한도도 탈퇴 코드를 세지 않는다")
    void countsSeparately() throws Exception {
        UUID stranger = f.account("ACTIVE");
        for (int i = 1; i <= 5; i++) {
            accepted("PROFILE_DELETE", "PROFILE", me, i);
            // 대상 ID가 같아도 용도로 나누는지 본다.
            accepted("SIGNUP", "SIGNUP_SESSION", account, i);
            accepted("WITHDRAWAL_REQUEST", "ACCOUNT", stranger, i);
        }

        assertThat(send(session).statusCode()).isEqualTo(201);

        jdbc.update("DELETE FROM email_verifications");
        for (int i = 1; i <= 5; i++) {
            accepted("WITHDRAWAL_REQUEST", "ACCOUNT", account, i);
        }
        assertThat(f.send("POST", "/me/profiles/" + me + "/deletion/email-challenges", bearer(session), null).statusCode()).isEqualTo(201);
    }

    /** 첫 요청이 메일을 보내는 동안(PENDING) 다른 세션의 요청을 끝까지 실행한다. 발송 중인 건을 빼고 세면 둘 다 보낸다. */
    @Test
    @DisplayName("한 번 남았을 때 아직 발송 중인 건도 세어, 그 사이 들어온 요청은 429다")
    void countsPending() throws Exception {
        for (int i = 1; i <= 4; i++) {
            accepted("WITHDRAWAL_REQUEST", "ACCOUNT", account, i);
        }
        UUID other = session(account);
        FutureTask<HttpResponse<String>> meanwhile = new FutureTask<>(() -> send(other));
        sender.duringNextSend.set(meanwhile);

        assertThat(send(session).statusCode()).isEqualTo(201);

        f.assertError(meanwhile.get(10, TimeUnit.SECONDS), 429, "EMAIL_CHALLENGE_RATE_LIMITED");
        assertThat(sender.sent).hasSize(1);
    }

    /** 세 요청을 계정 행 앞에 모두 세웠다가 푼다. 발송 중인 건을 세는지는 countsPending이 본다. */
    @Test
    @DisplayName("한 번 남았을 때 세 요청이 함께 오면 계정 잠금에서 기다렸다가 하나만 보낸다")
    void lastSlot() throws Exception {
        for (int i = 1; i <= 4; i++) {
            accepted("WITHDRAWAL_REQUEST", "ACCOUNT", account, i);
        }
        List<Future<HttpResponse<String>>> results = new ArrayList<>();
        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            try (HeldLock lock = HeldLock.on("SELECT id FROM accounts WHERE id = '" + account + "' FOR NO KEY UPDATE")) {
                for (int i = 0; i < 3; i++) {
                    UUID from = session(account);
                    results.add(pool.submit(() -> send(from)));
                }
                lock.awaitWaiters(3);
            }
            for (Future<HttpResponse<String>> result : results) {
                statuses.add(result.get(10, TimeUnit.SECONDS).statusCode());
            }
        }

        assertThat(statuses).containsExactlyInAnyOrder(201, 429, 429);
        assertThat(sender.sent).hasSize(1);
    }

    private void accepted(String purpose, String targetType, UUID target, int secondsAgo) {
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, secret_digest, send_status, send_deadline_at, "
                        + "accepted_at) VALUES (uuidv7(), ?, ?, ?, ?, ?, 'ACCEPTED', ?, ?)", purpose, targetType, target, account + "@example.com",
                new byte[32], ts(NOW.minusSeconds(secondsAgo)), ts(NOW.minusSeconds(secondsAgo)));
    }

    private HttpResponse<String> send(UUID from) throws Exception {
        return f.send("POST", PATH, bearer(from), null);
    }

    private String bearer(UUID from) {
        Instant now = clock.instant();
        return "Bearer " + issuer.issue(account, from, me, 1, now, now.plus(Duration.ofDays(1))).value();
    }

    private UUID challengeId(HttpResponse<String> res) {
        assertThat(res.statusCode()).isEqualTo(201);
        return UUID.fromString(f.body(res).get("challengeId").asString());
    }

    private UUID session(UUID owner) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO member_sessions (id, account_id, created_at, last_seen_at, idle_expires_at, absolute_expires_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", id, owner, ts(NOW), ts(NOW), ts(NOW.plus(Duration.ofDays(7))), ts(NOW.plus(Duration.ofDays(30))));
        return id;
    }

    private boolean active(UUID id) {
        return jdbc.queryForObject("SELECT issued_at IS NOT NULL AND invalidated_at IS NULL FROM email_verifications WHERE id = ?", Boolean.class, id);
    }

    private int rowCount() {
        return jdbc.queryForObject("SELECT count(*) FROM email_verifications", Integer.class);
    }

    private double rateLimited() {
        return Counters.value(meters, "plasurf.mail.rate_limited", "realm", "MEMBER", "purpose", "WITHDRAWAL_REQUEST");
    }
}
