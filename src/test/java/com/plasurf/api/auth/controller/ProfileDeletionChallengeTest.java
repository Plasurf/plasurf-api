package com.plasurf.api.auth.controller;

import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import com.plasurf.api.auth.service.MemberSessionService;
import com.plasurf.api.auth.service.ProfileDeletionChallengeService;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.infra.mail.EmailCodePurpose;
import com.plasurf.api.infra.mail.EmailCodeSender;
import com.plasurf.api.infra.mail.EmailSendResult;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.Counters;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import io.micrometer.core.instrument.MeterRegistry;
import java.lang.reflect.Field;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.hibernate.id.uuid.UuidVersion7Strategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 프로필 삭제 코드 발송을 실제 서버와 DB로 확인한다.
 * 기준: plasurf-docs design/api/openapi/member/profiles.yaml sendProfileDeletionCode, design/api/profiles.md "프로필 삭제 코드 발송",
 *       design/authentication.md "이메일 확인과 발송", design/api/README.md "이메일 코드 오류", design/data-model.md email_verifications,
 *       policies/product-policy.md "이메일 본인 확인"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class, ProfileDeletionChallengeTest.SenderBeans.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("프로필 삭제 코드 발송")
class ProfileDeletionChallengeTest {

    @Value("${local.server.port}")
    int port;

    @Value("${plasurf.email-code-hmac-key}")
    String hmacKey;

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

    @Autowired
    MeterRegistry meters;

    // 결과 기록이나 활성화 트랜잭션만 실패시키려고 감싼다. 다른 호출은 진짜로 실행된다.
    @MockitoSpyBean
    TransactionTemplate transaction;

    @Autowired
    ProfileDeletionChallengeService service;

    private SocialFixture f;
    private UUID account;
    /** 토큰의 프로필이자 기본 프로필 */
    private UUID me;
    /** 지우려는 같은 계정의 다른 프로필 */
    private UUID target;
    private UUID session;

    @TestConfiguration(proxyBeanMethods = false)
    static class SenderBeans {
        @Bean
        @Primary
        ScriptedSender scriptedSender() {
            return new ScriptedSender();
        }
    }

    /** 결과와 발송 중에 일어날 일을 테스트가 정하는 발송기. 받은 코드를 남긴다. */
    static class ScriptedSender implements EmailCodeSender {

        record Sent(EmailCodePurpose purpose, String email, String code) {
        }

        private static final Runnable NOTHING = () -> { };

        final List<Sent> sent = new CopyOnWriteArrayList<>();
        /** 다음 발송 한 번에만 실행한다. 그 안에서 다시 보내는 요청에는 실행하지 않는다. */
        final AtomicReference<Runnable> duringNextSend = new AtomicReference<>(NOTHING);
        volatile EmailSendResult result = EmailSendResult.ACCEPTED;

        @Override
        public EmailSendResult send(String email, String code) {
            return send(EmailCodePurpose.SIGNUP, email, code);
        }

        @Override
        public EmailSendResult send(EmailCodePurpose purpose, String email, String code) {
            sent.add(new Sent(purpose, email, code));
            duringNextSend.getAndSet(NOTHING).run();
            return result;
        }

        void reset() {
            sent.clear();
            duringNextSend.set(NOTHING);
            result = EmailSendResult.ACCEPTED;
        }
    }

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        clear();
        account = f.account("ACTIVE");
        me = f.profile(account, "PUBLIC");
        target = f.profile(account, "PUBLIC");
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
    @DisplayName("201과 challengeId, 10분 뒤 만료 시각을 응답하고, 대상 프로필과 시작 세션에 묶인 활성 행을 남긴다")
    void sendsCode(CapturedOutput output) throws Exception {
        LogCheck logs = LogCheck.fromNow(output);

        HttpResponse<String> res = send(session, target);

        assertThat(res.statusCode()).isEqualTo(201);
        f.assertNoStore(res);
        JsonNode body = f.body(res);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("challengeId", "expiresAt");
        assertThat(body.get("expiresAt").asString()).isEqualTo("2026-12-11T03:10:00Z");
        String email = jdbc.queryForObject("SELECT email FROM accounts WHERE id = ?", String.class, account);
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM email_verifications");
        ScriptedSender.Sent sent = sender.sent.getFirst();
        assertThat(sender.sent).hasSize(1);
        assertThat(sent.purpose()).isEqualTo(EmailCodePurpose.PROFILE_DELETE);
        assertThat(sent.email()).isEqualTo(email);
        assertThat(sent.code()).matches("[0-9]{6}");
        assertThat(row).containsEntry("id", UUID.fromString(body.get("challengeId").asString()))
                .containsEntry("purpose", "PROFILE_DELETE")
                .containsEntry("target_type", "PROFILE")
                .containsEntry("target_id", target)
                .containsEntry("session_id", session)
                .containsEntry("email", email)
                .containsEntry("send_status", "ACCEPTED")
                .containsEntry("accepted_at", SocialFixture.ts(NOW))
                .containsEntry("issued_at", SocialFixture.ts(NOW))
                .containsEntry("expires_at", SocialFixture.ts(NOW.plus(Duration.ofMinutes(10))))
                .containsEntry("failed_attempts", 0)
                .containsEntry("invalidated_at", null)
                .containsEntry("consumed_at", null);
        assertThat((byte[]) row.get("secret_digest")).isEqualTo(hmac(sent.code()));
        // 로그에 코드와 이메일 원문이 없다(docs/code-guide.md "9. 로그").
        logs.lacksCode("코드", sent.code()).lacks("이메일", email);
    }

    /** 삭제 테스트는 코드 행을 직접 넣으므로, 발송이 만든 행을 삭제가 찾는지는 여기서 이어서 본다(PR #84 리뷰). */
    @Test
    @DisplayName("메일로 받은 코드로 프로필을 지울 수 있고 코드는 소비된다")
    void sentCodeDeletesProfile() throws Exception {
        UUID challengeId = challengeId(send(session, target));
        String body = "{\"challengeId\":\"" + challengeId + "\",\"code\":\"" + sender.sent.getFirst().code() + "\"}";

        HttpResponse<String> res = f.send("POST", "/me/profiles/" + target + "/deletion", bearer(session), body);

        assertThat(res.statusCode()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT status FROM profiles WHERE id = ?", String.class, target)).isEqualTo("DELETED");
        assertThat(jdbc.queryForMap("SELECT verified_at, consumed_at FROM email_verifications WHERE id = ?", challengeId))
                .containsEntry("verified_at", SocialFixture.ts(NOW))
                .containsEntry("consumed_at", SocialFixture.ts(NOW));
    }

    /** 기준: "마지막 활성 프로필인지는 삭제를 확정할 때 확인한다" */
    @Test
    @DisplayName("마지막 활성 프로필이어도 보낸다")
    void sendsForLastProfile() throws Exception {
        f.deleteProfile(target);

        assertThat(send(session, me).statusCode()).isEqualTo(201);
    }

    @Nested
    @DisplayName("보낼 수 없는 요청은 메일을 보내지 않고 행을 만들지 않는다")
    class Rejected {

        @Test
        @DisplayName("없는 프로필과 다른 계정의 프로필은 삭제된 것이어도 404")
        void notMine() throws Exception {
            UUID others = f.member();
            UUID othersDeleted = f.member();
            f.deleteProfile(othersDeleted);

            rejected(send(session, UUID.randomUUID()), 404, "NOT_FOUND");
            rejected(send(session, others), 404, "NOT_FOUND");
            rejected(send(session, othersDeleted), 404, "NOT_FOUND");
        }

        @Test
        @DisplayName("이미 지운 내 프로필은 409 PROFILE_UNAVAILABLE")
        void deleted() throws Exception {
            f.deleteProfile(target);

            rejected(send(session, target), 409, "PROFILE_UNAVAILABLE");
        }

        @Test
        @DisplayName("토큰이 없으면 401 AUTHENTICATION_REQUIRED")
        void anonymous() throws Exception {
            rejected(f.send("POST", path(target), null, null), 401, "AUTHENTICATION_REQUIRED");
        }

        /** Access JWT는 로그아웃 뒤에도 만료까지 남는다. 이 API는 현재 세션이 유효해야 한다(문서 권한). */
        @Test
        @DisplayName("로그아웃했거나 만료됐거나 없거나 다른 계정의 세션이면 401 SESSION_UNAVAILABLE")
        void unusableSession() throws Exception {
            UUID expired = session(account);
            jdbc.update("UPDATE member_sessions SET idle_expires_at = ? WHERE id = ?", SocialFixture.ts(NOW), expired);
            UUID othersSession = session(f.account("ACTIVE"));
            memberSessionService.logoutSession(session);

            rejected(send(session, target), 401, "SESSION_UNAVAILABLE");
            rejected(send(expired, target), 401, "SESSION_UNAVAILABLE");
            rejected(send(UUID.randomUUID(), target), 401, "SESSION_UNAVAILABLE");
            rejected(send(othersSession, target), 401, "SESSION_UNAVAILABLE");
        }

        private void rejected(HttpResponse<String> res, int status, String code) {
            f.assertError(res, status, code);
            assertThat(rowCount()).isZero();
            assertThat(sender.sent).isEmpty();
        }
    }

    /** 기준: policies/product-policy.md "이메일 본인 확인" (인증을 묶는 범위, 재발급은 같은 용도와 인증 범위의 이전 코드를 폐기) */
    @Nested
    @DisplayName("새 코드를 활성화하면 같은 프로필과 같은 세션의 이전 코드만 무효가 된다")
    class Replacing {

        @Test
        @DisplayName("같은 세션에서 다시 받으면 이전 코드가 무효가 된다")
        void sameSession() throws Exception {
            UUID first = challengeId(send(session, target));

            UUID second = challengeId(send(session, target));

            assertThat(invalidatedAt(first)).isEqualTo(NOW);
            assertThat(active(second)).isTrue();
        }

        @Test
        @DisplayName("다른 세션이나 다른 프로필로 받은 코드는 그대로 유효하다")
        void otherScope() throws Exception {
            UUID first = challengeId(send(session, target));

            UUID otherSession = challengeId(send(session(account), target));
            UUID otherProfile = challengeId(send(session, me));

            assertThat(active(first)).isTrue();
            assertThat(active(otherSession)).isTrue();
            assertThat(active(otherProfile)).isTrue();
        }

        /** 기준: design/authentication.md "이메일 확인과 발송" 4 (늦게 도착한 발급 결과가 더 최근의 활성 코드를 덮어쓰지 않게 한다) */
        @Test
        @DisplayName("먼저 요청한 발송이 늦게 끝나면 503이고 나중에 요청한 코드가 유효하다")
        void lateResult() throws Exception {
            AtomicReference<UUID> later = new AtomicReference<>();
            sender.duringNextSend.set(() -> later.set(challengeId(call(() -> send(session, target)))));

            HttpResponse<String> late = send(session, target);

            f.assertError(late, 503, "EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE");
            assertThat(active(later.get())).isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM email_verifications WHERE issued_at IS NULL AND accepted_at IS NOT NULL",
                    Integer.class)).isEqualTo(1);
        }

        /**
         * 기준: design/authentication.md "이메일 확인과 발송" 4
         * 가설: 요청 순서를 앱 서버가 만든 ID로 비교하면, 먼저 요청을 받은 서버의 시계가 빠를 때 늦게 끝난 발송이 나중 코드를 덮어쓴다.
         * 확인: 앱이 ID를 만들 때 먼저 요청이 201이고 나중에 요청한 코드는 무효였다. DB가 만들면 503이고 유효하다(2026-12-24, #21).
         */
        @Test
        @DisplayName("먼저 요청을 받은 서버의 시계가 5초 빨라도, 늦게 끝난 먼저 요청은 503이고 나중에 요청한 코드가 유효하다")
        void lateResultFromServerWithFastClock() throws Exception {
            AtomicReference<UuidVersion7Strategy.State> serverClock = uuidClock();
            UuidVersion7Strategy.State original = serverClock.get();
            try {
                AtomicReference<UUID> later = new AtomicReference<>();
                sender.duringNextSend.set(() -> {
                    serverClock.set(stateAt(Instant.now()));
                    later.set(challengeId(call(() -> send(session, target))));
                });
                serverClock.set(stateAt(Instant.now().plusSeconds(5)));

                HttpResponse<String> late = send(session, target);

                f.assertError(late, 503, "EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE");
                assertThat(active(later.get())).isTrue();
                // 발송 시간 초과로 난 503이 아니라, 접수됐지만 활성화하지 않은 것이다.
                assertThat(jdbc.queryForObject("SELECT count(*) FROM email_verifications WHERE issued_at IS NULL AND accepted_at IS NOT NULL",
                        Integer.class)).isEqualTo(1);
            } finally {
                // 되돌리지 않으면 같은 JVM의 다른 테스트가 5초 앞선 ID를 받는다.
                serverClock.set(original);
            }
        }

        @Test
        @DisplayName("발송하는 동안 다른 세션이 코드를 받아도 둘 다 유효하다")
        void lateResultOfOtherSession() throws Exception {
            UUID other = session(account);
            AtomicReference<UUID> later = new AtomicReference<>();
            sender.duringNextSend.set(() -> later.set(challengeId(call(() -> send(other, target)))));

            UUID late = challengeId(send(session, target));

            assertThat(active(late)).isTrue();
            assertThat(active(later.get())).isTrue();
        }
    }

    /** 기준: design/authentication.md "이메일 확인과 발송" 2 (발송 응답은 트랜잭션 밖에서 기다린다) */
    @Test
    @DisplayName("트랜잭션 안에서 부르면 예외를 내고, 메일을 보내거나 행을 만들지 않는다")
    void rejectsOuterTransaction() {
        MemberPrincipal member = new MemberPrincipal(account, session, me, 1);

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> service.send(member, target)))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThat(sender.sent).isEmpty();
        assertThat(rowCount()).isZero();
    }

    /** 기준: design/api/README.md "이메일 코드 오류" (발송 실패, 접수 미확인, 활성화 실패 → 503, 사용 중인 코드는 원래 만료 시각까지 유효) */
    @Nested
    @DisplayName("발송이나 활성화를 확인하지 못하면 503이고 쓰던 코드는 그대로다")
    class DeliveryUnavailable {

        private UUID inUse;

        @BeforeEach
        void issueFirst() throws Exception {
            inUse = challengeId(send(session, target));
        }

        @ParameterizedTest(name = "{0} → {1}")
        @CsvSource({"FAILED, FAILED", "UNCONFIRMED, UNKNOWN"})
        @DisplayName("발송 실패와 접수 미확인")
        void notAccepted(EmailSendResult result, String sendStatus) throws Exception {
            sender.result = result;

            unavailable(send(session, target), sendStatus);
        }

        @Test
        @DisplayName("결과 기록 실패")
        void recordFails() throws Exception {
            doThrow(new CannotCreateTransactionException("DB 연결 실패 흉내")).when(transaction).executeWithoutResult(any());

            unavailable(send(session, target), "PENDING");
        }

        /** execute는 등록, 결과 기록(executeWithoutResult가 부른다), 활성화 순서로 불린다. 세 번째만 실패시킨다. */
        @Test
        @DisplayName("활성화 실패")
        void activationFails() throws Exception {
            doCallRealMethod().doCallRealMethod().doThrow(new CannotCreateTransactionException("DB 연결 실패 흉내"))
                    .when(transaction).execute(any());

            unavailable(send(session, target), "ACCEPTED");
        }

        private void unavailable(HttpResponse<String> res, String sendStatus) {
            f.assertError(res, 503, "EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE");
            assertNotIssued(sendStatus);
            assertThat(active(inUse)).isTrue();
        }

        private void assertNotIssued(String sendStatus) {
            Map<String, Object> row = jdbc.queryForMap("SELECT * FROM email_verifications WHERE id <> ?", inUse);
            assertThat(row).containsEntry("send_status", sendStatus).containsEntry("issued_at", null);
        }
    }

    /** 활성화 직전에 계정, 세션, 프로필을 다시 확인한다. 기준: design/authentication.md "이메일 확인과 발송" (대상, 소유권, 시작 세션 확인) */
    @Nested
    @DisplayName("발송하는 동안 요청할 수 없게 되면 코드를 활성화하지 않고 접수 기록만 남긴다")
    class ChangedWhileSending {

        @Test
        @DisplayName("로그아웃하면 401")
        void loggedOut() throws Exception {
            sender.duringNextSend.set(() -> memberSessionService.logoutSession(session));

            notActivated(send(session, target), 401, "SESSION_UNAVAILABLE");
        }

        @Test
        @DisplayName("대상 프로필이 지워지면 409")
        void targetDeleted() throws Exception {
            sender.duringNextSend.set(() -> f.deleteProfile(target));

            notActivated(send(session, target), 409, "PROFILE_UNAVAILABLE");
        }

        @Test
        @DisplayName("토큰의 프로필이 지워지면 409")
        void actorDeleted() throws Exception {
            sender.duringNextSend.set(() -> f.deleteProfile(me));

            notActivated(send(session, target), 409, "PROFILE_UNAVAILABLE");
        }

        @Test
        @DisplayName("계정이 탈퇴 예약되면 401")
        void withdrawing() throws Exception {
            sender.duringNextSend.set(() -> jdbc.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = ?, "
                    + "purge_after = ? WHERE id = ?", SocialFixture.ts(NOW), SocialFixture.ts(NOW.plus(Duration.ofDays(30))), account));

            notActivated(send(session, target), 401, "SESSION_UNAVAILABLE");
        }

        /** 활성화가 다른 트랜잭션의 커밋을 기다렸다가 바뀐 상태를 본다. 잠그기 전에 확인하면 옛 상태로 활성화한다. */
        @ParameterizedTest(name = "{0}")
        @CsvSource({"로그아웃, 401, SESSION_UNAVAILABLE", "프로필 삭제, 409, PROFILE_UNAVAILABLE"})
        @DisplayName("커밋되지 않은 변경이 있으면 기다렸다가 거절한다")
        void waitsForUncommitted(String change, int status, String code) throws Exception {
            String sql = change.equals("로그아웃")
                    ? "UPDATE member_sessions SET revoked_at = now(), revoke_reason = 'LOGOUT' WHERE id = '" + session + "'"
                    : "SELECT id FROM accounts WHERE id = '" + account + "' FOR NO KEY UPDATE; UPDATE profiles SET status = 'DELETED', "
                            + "username = NULL, nickname = NULL, visibility = NULL, deleted_at = now() WHERE id = '" + target + "'";
            CompletableFuture<Void> holder = new CompletableFuture<>();
            sender.duringNextSend.set(() -> holdUntilWaited(sql, () -> { }, holder));

            HttpResponse<String> res = send(session, target);

            holder.get(10, TimeUnit.SECONDS);
            notActivated(res, status, code);
        }

        /** 시각을 잠금 전에 읽으면 만료된 세션이 옛 시각으로 통과한다. */
        @Test
        @DisplayName("잠금을 기다리는 동안 세션이 만료되면 401")
        void expiresWhileWaiting() throws Exception {
            CompletableFuture<Void> holder = new CompletableFuture<>();
            sender.duringNextSend.set(() -> holdUntilWaited("SELECT id FROM member_sessions WHERE id = '" + session + "' FOR UPDATE",
                    () -> clock.set(NOW.plus(Duration.ofDays(8))), holder));

            HttpResponse<String> res = send(session, target);

            holder.get(10, TimeUnit.SECONDS);
            notActivated(res, 401, "SESSION_UNAVAILABLE");
        }

        private void notActivated(HttpResponse<String> res, int status, String code) {
            f.assertError(res, status, code);
            assertThat(jdbc.queryForMap("SELECT send_status, issued_at FROM email_verifications"))
                    .containsEntry("send_status", "ACCEPTED").containsEntry("issued_at", null);
        }
    }

    /** 기준: policies/product-policy.md "가입, 프로필 삭제, 탈퇴 인증 메일 발송 한도", design/data-model.md email_verifications */
    @Nested
    @DisplayName("발송 한도는 계정별로 직전 10분에 5회다")
    class RateLimit {

        @Test
        @DisplayName("프로필과 세션을 바꿔 보낸 건을 합산하고, 여섯 번째는 429와 Retry-After를 응답한다")
        void limited() throws Exception {
            UUID deleted = f.profile(account, "PUBLIC");
            UUID other = session(account);
            List<UUID[]> requests = List.of(new UUID[] {session, deleted}, new UUID[] {session, target}, new UUID[] {session, target},
                    new UUID[] {other, target}, new UUID[] {other, me});
            for (UUID[] request : requests) {
                challengeId(send(request[0], request[1]));
                clock.set(clock.instant().plusSeconds(60));
            }
            f.deleteProfile(deleted);
            double rateLimited = rateLimited();

            HttpResponse<String> res = send(session, me);

            assertThat(rateLimited()).isEqualTo(rateLimited + 1);
            f.assertError(res, 429, "EMAIL_CHALLENGE_RATE_LIMITED");
            // 첫 발송(NOW)이 10분 구간을 벗어나는 NOW+10분까지. 지금은 NOW+5분이다.
            assertThat(res.headers().firstValue("Retry-After")).hasValue("300");
            assertThat(rowCount()).isEqualTo(5);
            assertThat(sender.sent).hasSize(5);
        }

        @Test
        @DisplayName("정확히 10분 전 접수, 다른 계정, 가입과 탈퇴의 발송, 실패했거나 접수를 확인하지 못한 발송은 세지 않는다")
        void excluded() throws Exception {
            insertAccepted("PROFILE_DELETE", "PROFILE", target, NOW.minus(Duration.ofMinutes(10)));
            UUID others = f.member();
            for (int i = 1; i <= 5; i++) {
                insertAccepted("PROFILE_DELETE", "PROFILE", others, NOW.minusSeconds(i));
                insertAccepted("SIGNUP", "SIGNUP_SESSION", UUID.randomUUID(), NOW.minusSeconds(i));
                insertAccepted("WITHDRAWAL_REQUEST", "ACCOUNT", account, NOW.minusSeconds(i));
                insert("PROFILE_DELETE", "PROFILE", target, "FAILED", NOW.minusSeconds(i), null);
                // 집계 대상은 접수가 확인된 건이다(policies/product-policy.md "이메일 본인 확인").
                insert("PROFILE_DELETE", "PROFILE", target, "UNKNOWN", NOW.minusSeconds(i), null);
            }
            for (int i = 1; i <= 4; i++) {
                insertAccepted("PROFILE_DELETE", "PROFILE", target, NOW.minusSeconds(i));
            }

            assertThat(send(session, target).statusCode()).isEqualTo(201);
        }

        /** 결과를 기록하기 전인 건을 빼면 그 사이 들어온 요청이 한도를 넘긴다(findSignupSendTimes와 같은 이유). */
        @Test
        @DisplayName("결과를 아직 기록하지 않은 건도 센다")
        void countsPending() throws Exception {
            for (int i = 1; i <= 4; i++) {
                insertAccepted("PROFILE_DELETE", "PROFILE", target, NOW.minusSeconds(i));
            }
            insert("PROFILE_DELETE", "PROFILE", me, "PENDING", NOW.minusMillis(1), null);

            f.assertError(send(session, target), 429, "EMAIL_CHALLENGE_RATE_LIMITED");
        }

        /** 기준: design/authentication.md "이메일 확인과 발송" 1 (접수 뒤 활성화에 실패한 건도 집계 구간 안이면 센다) */
        @Test
        @DisplayName("접수 뒤 활성화에 실패한 건도 세어, 그 건이 다섯 번째면 다음 요청은 보내지 않고 429")
        void countsFailedActivation() throws Exception {
            for (int i = 1; i <= 4; i++) {
                challengeId(send(session, target));
            }
            // 등록과 결과 기록은 그대로 하고 활성화만 실패시킨다. 다음 요청은 다시 정상으로 부른다.
            doCallRealMethod().doCallRealMethod().doThrow(new CannotCreateTransactionException("DB 연결 실패 흉내")).doCallRealMethod()
                    .when(transaction).execute(any());
            f.assertError(send(session, target), 503, "EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE");

            f.assertError(send(session, target), 429, "EMAIL_CHALLENGE_RATE_LIMITED");

            assertThat(sender.sent).hasSize(5);
            assertThat(rowCount()).isEqualTo(5);
        }

        /**
         * 세 요청을 계정 행 앞에 모두 세웠다가 한꺼번에 푼다. 아래의 8개 동시 요청만으로는 계정 잠금이 없어도 겹치지 않아 통과할 수 있다
         * (잠금을 지우고 확인, 2026-12-13).
         */
        @Test
        @DisplayName("한 번 남았을 때 서로 다른 세션의 세 요청이 계정 잠금에서 함께 기다렸다가 하나만 보낸다")
        void lastSlot() throws Exception {
            for (int i = 1; i <= 4; i++) {
                insertAccepted("PROFILE_DELETE", "PROFILE", target, NOW.minusSeconds(i));
            }
            CompletableFuture<Void> holder = new CompletableFuture<>();
            holdUntilWaited("SELECT id FROM accounts WHERE id = '" + account + "' FOR NO KEY UPDATE", 3, () -> { }, holder);
            List<Future<Integer>> results = new ArrayList<>();
            try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
                for (UUID to : List.of(target, me, target)) {
                    UUID from = session(account);
                    results.add(pool.submit(() -> send(from, to).statusCode()));
                }
            }

            holder.get(10, TimeUnit.SECONDS);
            assertThat(results).extracting(Future::get).containsExactlyInAnyOrder(201, 429, 429);
            assertThat(sender.sent).hasSize(1);
        }

        @Test
        @DisplayName("여러 세션과 프로필로 8개를 동시에 보내도 접수는 5건이다")
        void concurrent() throws Exception {
            List<Callable<Integer>> calls = new ArrayList<>();
            CountDownLatch start = new CountDownLatch(1);
            for (int i = 0; i < 8; i++) {
                UUID from = session(account);
                UUID to = i % 2 == 0 ? target : me;
                calls.add(() -> {
                    start.await();
                    return send(from, to).statusCode();
                });
            }
            List<Future<Integer>> results = new ArrayList<>();
            try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
                calls.forEach(call -> results.add(pool.submit(call)));
                start.countDown();
            }

            Map<Integer, Integer> statuses = new HashMap<>();
            for (Future<Integer> result : results) {
                statuses.merge(result.get(), 1, Integer::sum);
            }
            assertThat(statuses).isEqualTo(Map.of(201, 5, 429, 3));
            assertThat(sender.sent).hasSize(5);
        }
    }

    private String path(UUID profile) {
        return "/me/profiles/" + profile + "/deletion/email-challenges";
    }

    private HttpResponse<String> send(UUID session, UUID profile) throws Exception {
        return f.send("POST", path(profile), bearer(session), null);
    }

    private String bearer(UUID session) {
        Instant now = clock.instant();
        return "Bearer " + issuer.issue(account, session, me, 1, now, now.plus(Duration.ofDays(1))).value();
    }

    /**
     * 앱 서버가 UUIDv7을 만들 때 쓰는 시계 상태. 서버마다 시계가 다른 상황을 흉내 낸다.
     * Hibernate는 마지막 시각이 지금보다 앞서 있으면 그 시각으로 ID를 만든다. 공개된 방법이 없어 내부 필드를 연다.
     */
    @SuppressWarnings("unchecked")
    private static AtomicReference<UuidVersion7Strategy.State> uuidClock() throws ReflectiveOperationException {
        Field field = UuidVersion7Strategy.class.getDeclaredField("lastState");
        field.setAccessible(true);
        return (AtomicReference<UuidVersion7Strategy.State>) field.get(UuidVersion7Strategy.INSTANCE);
    }

    private static UuidVersion7Strategy.State stateAt(Instant time) {
        return new UuidVersion7Strategy.State(time, 1L, 0L);
    }

    private static <T> T call(Callable<T> call) {
        try {
            return call.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private UUID challengeId(HttpResponse<String> res) {
        assertThat(res.statusCode()).isEqualTo(201);
        return UUID.fromString(f.body(res).get("challengeId").asString());
    }

    private UUID session(UUID owner) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO member_sessions (id, account_id, created_at, last_seen_at, idle_expires_at, absolute_expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)", id, owner, SocialFixture.ts(NOW), SocialFixture.ts(NOW),
                SocialFixture.ts(NOW.plus(Duration.ofDays(7))), SocialFixture.ts(NOW.plus(Duration.ofDays(30))));
        return id;
    }

    private void insertAccepted(String purpose, String targetType, UUID targetId, Instant acceptedAt) {
        insert(purpose, targetType, targetId, "ACCEPTED", acceptedAt, acceptedAt);
    }

    private void insert(String purpose, String targetType, UUID targetId, String status, Instant sendDeadlineAt, Instant acceptedAt) {
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, secret_digest, send_status, send_deadline_at, "
                        + "accepted_at) VALUES (uuidv7(), ?, ?, ?, 'a@example.com', ?, ?, ?, ?)", purpose, targetType, targetId, new byte[32], status,
                SocialFixture.ts(sendDeadlineAt), acceptedAt == null ? null : SocialFixture.ts(acceptedAt));
    }

    private Instant invalidatedAt(UUID id) {
        Timestamp value = jdbc.queryForObject("SELECT invalidated_at FROM email_verifications WHERE id = ?", Timestamp.class, id);
        return value == null ? null : value.toInstant();
    }

    private boolean active(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM email_verifications WHERE id = ? AND issued_at IS NOT NULL AND invalidated_at IS NULL "
                + "AND expires_at = issued_at + interval '10 minutes'", Integer.class, id) == 1;
    }

    private int rowCount() {
        return jdbc.queryForObject("SELECT count(*) FROM email_verifications", Integer.class);
    }

    private byte[] hmac(String code) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hmacKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return mac.doFinal(code.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 다른 연결에서 sql을 실행한 채 돌아온다. 그 뒤 별도 스레드가 이 연결에 막힌 요청이 생길 때까지 기다렸다가 beforeCommit을 하고 커밋한다.
     * 막힌 요청이 5초 안에 없으면 done이 실패로 끝난다.
     */
    private void holdUntilWaited(String sql, Runnable beforeCommit, CompletableFuture<Void> done) {
        holdUntilWaited(sql, 1, beforeCommit, done);
    }

    /** @param waiters 커밋하기 전에 이 연결에 막혀 있어야 하는 요청 수 */
    private void holdUntilWaited(String sql, int waiters, Runnable beforeCommit, CompletableFuture<Void> done) {
        HeldLock lock = HeldLock.on(sql);
        Thread.ofVirtual().start(() -> {
            try (lock) {
                lock.awaitWaiters(waiters);
                beforeCommit.run();
                lock.commit();
                done.complete(null);
            } catch (Throwable e) {
                done.completeExceptionally(e);
            }
        });
    }

    private double rateLimited() {
        return Counters.value(meters, "plasurf.mail.rate_limited", "realm", "MEMBER", "purpose", "PROFILE_DELETE");
    }
}
