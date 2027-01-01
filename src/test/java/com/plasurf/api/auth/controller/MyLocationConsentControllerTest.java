package com.plasurf.api.auth.controller;

import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.ConsentDocumentFixtures;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 현재 위치 이용 동의의 조회, 동의, 철회를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/authentication.md "현재 위치 이용 동의", openapi member/location-consent.yaml,
 *       design/data-model.md account_location_consents (모두 plasurf-docs 08782de)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("현재 위치 이용 동의 API")
class MyLocationConsentControllerTest {

    private static final String PATH = "/me/location-consent";
    private static final String CODE = "locationInformation";
    private static final String OLD = "2026-01-01";
    private static final String CURRENT = "2026-12-01";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    FixedTestClock.Adjustable clock;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private SocialFixture f;
    private UUID account;
    private UUID me;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        clear();
        account = f.account("ACTIVE");
        me = f.profile(account, "PUBLIC");
    }

    @AfterEach
    void tearDown() {
        clock.reset();
        clear();
    }

    @Test
    @DisplayName("시행 중인 문서가 있고 동의하지 않았으면 200 { document, consented: false }, 캐시 금지")
    void readsDocumentBeforeConsent() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));

        JsonNode body = expect(get(me), 200);

        assertThat(body.propertyNames()).containsExactlyInAnyOrder("document", "consented");
        assertThat(body.get("consented").asBoolean()).isFalse();
        assertDocument(body.get("document"), CURRENT);
    }

    @Test
    @DisplayName("시행 중인 문서가 없으면 document 키를 null로 담은 200이고 ERROR를 남기지 않는다")
    void readsNullDocument(CapturedOutput output) throws Exception {
        LogCheck log = LogCheck.fromNow(output);

        JsonNode body = expect(get(me), 200);

        assertThat(body.propertyNames()).containsExactlyInAnyOrder("document", "consented");
        assertThat(body.get("document").isNull()).isTrue();
        assertThat(body.get("consented").asBoolean()).isFalse();
        log.hasLines(0, "ERROR", CODE);
    }

    @Test
    @DisplayName("시행 중인 버전에 동의하면 200 { document, consented: true }이고 조회에도 보인다")
    void accepts() throws Exception {
        document(CURRENT, NOW);

        JsonNode body = expect(put(me, CURRENT), 200);

        assertThat(body.propertyNames()).containsExactlyInAnyOrder("document", "consented");
        assertThat(body.get("consented").asBoolean()).isTrue();
        assertDocument(body.get("document"), CURRENT);
        assertThat(consented(me)).isTrue();
        assertThat(rows()).containsExactly(new Row(CURRENT, NOW, null, null));
    }

    @Test
    @DisplayName("이미 동의한 버전에 다시 동의하면 같은 200이고 이력을 더하지 않는다")
    void acceptsSameVersionOnce() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));
        JsonNode first = expect(put(me, CURRENT), 200);
        clock.set(NOW.plusSeconds(10));

        assertThat(expect(put(me, CURRENT), 200)).isEqualTo(first);
        assertThat(rows()).containsExactly(new Row(CURRENT, NOW, null, null));
    }

    @Test
    @DisplayName("새 버전에 동의하면 옛 행을 REPLACED로 끝내고 같은 시각의 새 행을 만든다")
    void replacesOldVersion() throws Exception {
        document(OLD, NOW.minus(Duration.ofDays(30)));
        document(CURRENT, NOW.minusSeconds(60));
        row(OLD, NOW.minus(Duration.ofDays(1)));

        assertThat(expect(put(me, CURRENT), 200).get("consented").asBoolean()).isTrue();

        assertThat(rows()).containsExactly(
                new Row(OLD, NOW.minus(Duration.ofDays(1)), NOW, "REPLACED"),
                new Row(CURRENT, NOW, null, null));
    }

    @Test
    @DisplayName("옛 버전에만 동의했으면 false이고, 철회하면 그 행을 WITHDRAWN으로 끝낸다")
    void treatsOldVersionAsNotConsented() throws Exception {
        document(OLD, NOW.minus(Duration.ofDays(30)));
        document(CURRENT, NOW.minusSeconds(60));
        row(OLD, NOW.minus(Duration.ofDays(1)));

        assertThat(consented(me)).isFalse();
        expectNoContent(delete(me));

        assertThat(rows()).containsExactly(new Row(OLD, NOW.minus(Duration.ofDays(1)), NOW, "WITHDRAWN"));
    }

    @Test
    @DisplayName("시행 시각이 오지 않은 새 버전은 시행 중이 아니어서 409 LOCATION_CONSENT_CHANGED다")
    void rejectsFutureVersion() throws Exception {
        document(OLD, NOW.minus(Duration.ofDays(30)));
        document(CURRENT, NOW.plusSeconds(1));

        f.assertError(put(me, CURRENT), 409, "LOCATION_CONSENT_CHANGED");
        assertDocument(expect(get(me), 200).get("document"), OLD);
        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("시행 중인 버전과 다른 값은 409이고 쓰지 않는다. 공백만 있는 값도 409다")
    void rejectsOtherVersion() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));

        f.assertError(put(me, OLD), 409, "LOCATION_CONSENT_CHANGED");
        f.assertError(put(me, "   "), 409, "LOCATION_CONSENT_CHANGED");
        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("시행 중인 문서가 없으면 PUT은 503 CONSENT_DOCUMENT_UNAVAILABLE이고 버전 없이 ERROR를 남긴다")
    void rejectsPutWithoutDocument(CapturedOutput output) throws Exception {
        LogCheck log = LogCheck.fromNow(output);

        f.assertError(put(me, "version-not-to-log"), 503, "CONSENT_DOCUMENT_UNAVAILABLE");

        log.hasLines(1, "ERROR", CODE).lacks("보낸 버전", "version-not-to-log");
        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("version이 없거나 문자열이 아니거나 비어 있으면 400 VALIDATION_FAILED다")
    void rejectsInvalidBody() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));

        for (String body : new String[] {"{}", "{\"version\":null}", "{\"version\":\"\"}", "{\"version\":1}", "{\"version\":true}",
                "{\"version\":[\"" + CURRENT + "\"]}", null}) {
            f.assertError(f.send("PUT", PATH, f.bearer(me), body == null ? "" : body), 400, "VALIDATION_FAILED");
        }
        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("철회는 동의나 문서가 없어도 204이고 캐시를 금지한다")
    void withdrawsWithoutConsentOrDocument() throws Exception {
        expectNoContent(delete(me));
        document(CURRENT, NOW.minusSeconds(60));
        expectNoContent(delete(me));
        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("두 번 철회해도 처음 철회 시각이 남고, 철회 뒤 같은 버전에 동의하면 새 행이 생긴다")
    void keepsHistoryAcrossWithdrawals() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));
        expect(put(me, CURRENT), 200);
        clock.set(NOW.plusSeconds(10));
        expectNoContent(delete(me));
        assertThat(consented(me)).isFalse();
        clock.set(NOW.plusSeconds(20));
        expectNoContent(delete(me));

        assertThat(rows()).containsExactly(new Row(CURRENT, NOW, NOW.plusSeconds(10), "WITHDRAWN"));

        expect(put(me, CURRENT), 200);

        assertThat(consented(me)).isTrue();
        assertThat(rows()).containsExactly(
                new Row(CURRENT, NOW, NOW.plusSeconds(10), "WITHDRAWN"),
                new Row(CURRENT, NOW.plusSeconds(20), null, null));
    }

    @Test
    @DisplayName("시계가 동의 시각보다 뒤에 있어도 철회가 성공하고 종료 시각은 동의 시각이다")
    void withdrawsWhenClockIsBehind() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));
        row(CURRENT, NOW.plusSeconds(10));

        expectNoContent(delete(me));

        assertThat(rows()).containsExactly(new Row(CURRENT, NOW.plusSeconds(10), NOW.plusSeconds(10), "WITHDRAWN"));
    }

    @Test
    @DisplayName("시계가 동의 시각보다 뒤에 있어도 교체가 성공하고 옛 행의 종료 시각과 새 행의 동의 시각이 같다")
    void replacesWhenClockIsBehind() throws Exception {
        document(OLD, NOW.minus(Duration.ofDays(30)));
        document(CURRENT, NOW.minusSeconds(60));
        row(OLD, NOW.plusSeconds(10));

        expect(put(me, CURRENT), 200);

        assertThat(rows()).containsExactly(
                new Row(OLD, NOW.plusSeconds(10), NOW.plusSeconds(10), "REPLACED"),
                new Row(CURRENT, NOW.plusSeconds(10), null, null));
    }

    @Test
    @DisplayName("동의는 계정에 붙는다. 같은 계정의 다른 프로필에도 보이고 다른 계정에는 영향이 없다")
    void belongsToAccount() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));
        UUID second = f.profile(account, "PUBLIC");
        UUID other = f.member();
        expect(put(me, CURRENT), 200);

        assertThat(consented(second)).isTrue();
        assertThat(consented(other)).isFalse();

        expect(put(other, CURRENT), 200);
        expectNoContent(delete(second));

        assertThat(consented(me)).isFalse();
        assertThat(consented(other)).isTrue();
    }

    @Test
    @DisplayName("가입 때 받은 위치정보 동의(account_consents)는 보지 않는다")
    void ignoresSignupConsent() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));
        jdbc.update("INSERT INTO account_consents (account_id, consent_code, version, accepted_at) VALUES (?, ?, ?, ?)",
                account, CODE, CURRENT, Timestamp.from(NOW));

        assertThat(consented(me)).isFalse();
    }

    @Test
    @DisplayName("토큰이 없으면 세 메서드 모두 401 AUTHENTICATION_REQUIRED다")
    void requiresToken() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));

        f.assertError(f.send("GET", PATH, null, null), 401, "AUTHENTICATION_REQUIRED");
        f.assertError(f.send("PUT", PATH, null, json(CURRENT)), 401, "AUTHENTICATION_REQUIRED");
        f.assertError(f.send("DELETE", PATH, null, null), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    @DisplayName("삭제된 프로필의 토큰은 세 메서드 모두 409 PROFILE_UNAVAILABLE이다")
    void rejectsDeletedProfile() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));
        UUID second = f.profile(account, "PUBLIC");
        f.deleteProfile(second);

        f.assertError(get(second), 409, "PROFILE_UNAVAILABLE");
        f.assertError(put(second, CURRENT), 409, "PROFILE_UNAVAILABLE");
        f.assertError(delete(second), 409, "PROFILE_UNAVAILABLE");
        assertThat(rows()).isEmpty();
    }

    @Test
    @DisplayName("같은 계정의 동시 동의는 계정 잠금에서 차례를 기다려 모두 200이고 한 행이다")
    void serializesConcurrentAccepts() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));
        String authorization = f.bearer(me);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try (HeldLock held = lockAccount()) {
            List<Future<HttpResponse<String>>> waiting = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                waiting.add(pool.submit(() -> f.send("PUT", PATH, authorization, json(CURRENT))));
            }
            held.awaitWaiters(4);
            held.commit();

            for (Future<HttpResponse<String>> response : waiting) {
                expect(response.get(30, TimeUnit.SECONDS), 200);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(rows()).containsExactly(new Row(CURRENT, NOW, null, null));
    }

    @Test
    @DisplayName("동의 시각은 계정 잠금을 얻은 뒤에 읽는다")
    void readsClockAfterLock() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));
        String authorization = f.bearer(me);

        HttpResponse<String> res = whileLocked(() -> f.send("PUT", PATH, authorization, json(CURRENT)),
                held -> clock.set(NOW.plusSeconds(5)));

        expect(res, 200);
        assertThat(rows()).containsExactly(new Row(CURRENT, NOW.plusSeconds(5), null, null));
    }

    @Test
    @DisplayName("잠금을 기다리는 사이 탈퇴 예약되면 401 SESSION_UNAVAILABLE이고 동의도 철회도 쓰지 않는다")
    void rechecksAccountAfterLock() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));
        assertNothingWrittenAfter("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = now(), "
                + "purge_after = now() + interval '30 days' WHERE id = ?", account, me, 401, "SESSION_UNAVAILABLE");
    }

    @Test
    @DisplayName("잠금을 기다리는 사이 프로필이 삭제되면 409 PROFILE_UNAVAILABLE이고 동의도 철회도 쓰지 않는다")
    void rechecksProfileAfterLock() throws Exception {
        document(CURRENT, NOW.minusSeconds(60));
        UUID second = f.profile(account, "PUBLIC");
        assertNothingWrittenAfter("UPDATE profiles SET status = 'DELETED', username = NULL, nickname = NULL, visibility = NULL, "
                + "deleted_at = now() WHERE id = ?", second, second, 409, "PROFILE_UNAVAILABLE");
    }

    /** 잠금을 쥔 쪽이 change를 커밋한 뒤 PUT과 DELETE가 각각 거절되고 이력이 그대로인지 본다. */
    private void assertNothingWrittenAfter(String change, UUID changed, UUID profile, int status, String code) throws Exception {
        String authorization = f.bearer(profile);
        for (String method : List.of("PUT", "DELETE")) {
            if (method.equals("DELETE")) {
                row(CURRENT, NOW);
            }
            List<Row> before = rows();
            // 앞 차례가 바꾼 상태를 되돌려야 요청 처음의 확인을 통과한다.
            jdbc.update("UPDATE accounts SET status = 'ACTIVE', withdrawal_requested_at = NULL, purge_after = NULL WHERE id = ?", account);
            jdbc.update("UPDATE profiles SET status = 'ACTIVE', username = ?, nickname = '닉', visibility = 'PUBLIC', deleted_at = NULL "
                    + "WHERE id = ?", SocialFixture.username(profile), profile);

            HttpResponse<String> res = whileLocked(
                    () -> f.send(method, PATH, authorization, method.equals("PUT") ? json(CURRENT) : null),
                    held -> assertThat(held.update(change, changed)).isEqualTo(1));

            f.assertError(res, status, code);
            assertThat(rows()).isEqualTo(before);
        }
    }

    private interface Meanwhile {
        void run(HeldLock held) throws Exception;
    }

    /** 계정 행을 잠근 채 요청을 보내고, 요청이 그 잠금을 기다리면 meanwhile을 실행한 뒤 커밋한다. */
    private HttpResponse<String> whileLocked(Callable<HttpResponse<String>> call, Meanwhile meanwhile) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (HeldLock held = lockAccount()) {
            Future<HttpResponse<String>> waiting = pool.submit(call);
            held.awaitWaiters(1);
            meanwhile.run(held);
            held.commit();
            return waiting.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    /** 앱의 계정 잠금과 같은 강도다. FOR UPDATE면 앱이 잠그지 않아도 INSERT의 FK 확인이 기다려 시험이 되지 않는다. */
    private HeldLock lockAccount() {
        return HeldLock.on("SELECT id FROM accounts WHERE id = ? FOR NO KEY UPDATE", account);
    }

    private HttpResponse<String> get(UUID profile) throws Exception {
        return f.send("GET", PATH, f.bearer(profile), null);
    }

    private HttpResponse<String> put(UUID profile, String version) throws Exception {
        return f.send("PUT", PATH, f.bearer(profile), json(version));
    }

    private HttpResponse<String> delete(UUID profile) throws Exception {
        return f.send("DELETE", PATH, f.bearer(profile), null);
    }

    private static String json(String version) {
        return "{\"version\":\"" + version + "\"}";
    }

    private boolean consented(UUID profile) throws Exception {
        return expect(get(profile), 200).get("consented").asBoolean();
    }

    private JsonNode expect(HttpResponse<String> res, int status) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        f.assertNoStore(res);
        return f.body(res);
    }

    private void expectNoContent(HttpResponse<String> res) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(204);
        f.assertNoStore(res);
    }

    private static void assertDocument(JsonNode document, String version) {
        assertThat(document.propertyNames()).containsExactlyInAnyOrder("code", "version", "title", "documentUrl");
        assertThat(document.get("code").asString()).isEqualTo(CODE);
        assertThat(document.get("version").asString()).isEqualTo(version);
        assertThat(document.get("title").asString()).isEqualTo(CODE + " " + version);
        assertThat(document.get("documentUrl").asString()).isEqualTo("/legal/" + CODE + "/" + version);
    }

    private void document(String version, Instant effectiveAt) {
        ConsentDocumentFixtures.insert(owner, CODE, version, effectiveAt);
    }

    /** 현재 계정의 종료되지 않은 행 */
    private void row(String version, Instant acceptedAt) {
        jdbc.update("INSERT INTO account_location_consents (id, account_id, consent_code, version, accepted_at) VALUES (uuidv7(), ?, ?, ?, ?)",
                account, CODE, version, Timestamp.from(acceptedAt));
    }

    private record Row(String version, Instant acceptedAt, Instant endedAt, String endReason) {
    }

    /** 현재 계정의 이력. id가 uuidv7이라 만든 순서다. */
    private List<Row> rows() {
        return jdbc.query("SELECT version, accepted_at, ended_at, end_reason FROM account_location_consents WHERE account_id = ? ORDER BY id",
                (rs, n) -> new Row(rs.getString(1), rs.getTimestamp(2).toInstant(),
                        rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant(), rs.getString(4)),
                account);
    }

    /** 이력은 회원 계정에 DELETE 권한이 없어 소유자 계정으로 지운다. 남기면 다른 테스트의 계정 정리가 FK에 걸린다. */
    private void clear() {
        owner.update("DELETE FROM account_location_consents");
        jdbc.update("DELETE FROM account_consents");
        f.clear();
        owner.update("DELETE FROM consent_document_versions");
    }
}
