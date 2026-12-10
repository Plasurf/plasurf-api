package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.catchThrowableOfType;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.auth.service.MemberSessionService;
import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 현재 탭의 프로필 전환(POST /auth/session/profile). 대상은 MemberSessionController.switchProfile이다.
 * 갱신 테스트(MemberSessionControllerTest)와 클래스를 나눈 이유: 로그인, 로그아웃이 같은 테스트 클래스에 동시에 들어가는 중이라 충돌을 줄인다.
 * 토큰 자체의 검증(만료, 서명, 계정 상태, 토큰 프로필)은 MyAccountControllerTest가 본다. 여기서는 전환의 처리 조건을 본다.
 * 주의: Access JWT와 갱신 토큰 원문이 실패 출력에 나오지 않게, 토큰은 클레임과 고정 설명으로 확인한다.
 * 기준: plasurf-docs 611036d design/api/authentication.md "현재 탭의 프로필 전환", "세션 사용 규칙",
 *       design/api/openapi/member/authentication.yaml switchActiveProfile, AccessSession
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, MemberSessionProfileSwitchTest.TestBeans.class})
@DisplayName("현재 탭의 프로필 전환 API")
class MemberSessionProfileSwitchTest {

    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String SWITCH = "/api/v1/auth/session/profile";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    MemberSessionService memberSessionService;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @BeforeEach
    void setUp() {
        clear();
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("200 { accessToken, expiresAt, profileId }, 캐시 금지, Set-Cookie 없음. 새 JWT는 같은 계정, 같은 sid, 새 프로필, 계정의 현재 auth_version")
    void switchesProfile() throws Exception {
        Login login = login();
        UUID second = insertProfile(login.account(), false, "ACTIVE");
        jdbc.update("UPDATE accounts SET auth_version = 3 WHERE id = ?", login.account());

        HttpResponse<String> res = switchTo(bearer(login, login.profile(), 3), profileBody(second.toString()));

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
        assertThat(res.headers().allValues("Set-Cookie").size()).as("Set-Cookie 없음").isZero();
        JsonNode body = json.readTree(res.body());
        assertThat(body.propertyNames()).as("응답 필드").containsExactlyInAnyOrder("accessToken", "expiresAt", "profileId");
        assertThat(body.get("profileId").asString()).as("선택한 프로필").isEqualTo(second.toString());
        Instant expiresAt = Instant.parse(body.get("expiresAt").asString());
        assertThat(expiresAt).as("Access JWT 만료 = 지금 + 5분").isEqualTo(NOW.plus(Duration.ofMinutes(5)));
        JWTClaimsSet claims = SignedJWT.parse(body.get("accessToken").asString()).getJWTClaimsSet();
        assertThat(claims.getSubject()).as("sub = 계정").isEqualTo(login.account().toString());
        assertThat(claims.getStringClaim("sid")).as("sid = 같은 세션").isEqualTo(login.session().toString());
        assertThat(claims.getStringClaim("profile_id")).as("profile_id = 새 프로필").isEqualTo(second.toString());
        assertThat(claims.getLongClaim("auth_version")).as("auth_version = 계정의 현재 값").isEqualTo(3L);
        assertThat(claims.getIssueTime().toInstant()).as("iat").isEqualTo(NOW);
        assertThat(claims.getExpirationTime().toInstant()).as("exp = 응답 expiresAt").isEqualTo(expiresAt);
        assertThat(meProfile(body.get("accessToken").asString())).as("새 JWT로 내 계정 조회한 현재 프로필").isEqualTo(second.toString());
    }

    @Test
    @DisplayName("세션 행(last_seen_at, 유휴 만료, 폐기), 갱신 토큰, 기본 프로필을 바꾸지 않고 이전 탭의 JWT도 그대로 쓸 수 있다")
    void keepsSessionTokenAndOtherTabs() throws Exception {
        Login login = login();
        UUID second = insertProfile(login.account(), false, "ACTIVE");
        String previous = bearer(login, login.profile(), 1);
        Map<String, Object> sessionBefore = sessionRow(login);
        List<Map<String, Object>> tokensBefore = tokenRows(login);

        HttpResponse<String> res = switchTo(previous, profileBody(second.toString()));

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        assertThat(sessionRow(login)).as("세션 행").isEqualTo(sessionBefore);
        assertThat(tokenRows(login)).as("갱신 토큰 행").isEqualTo(tokensBefore);
        assertThat(jdbc.queryForObject("SELECT is_default FROM profiles WHERE id = ?", Boolean.class, login.profile())).as("기본 프로필 유지").isTrue();
        assertThat(jdbc.queryForObject("SELECT is_default FROM profiles WHERE id = ?", Boolean.class, second)).as("선택한 프로필은 기본이 아님").isFalse();
        assertThat(meProfile(previous.substring("Bearer ".length()))).as("이전 탭 JWT의 프로필").isEqualTo(login.profile().toString());
    }

    @Test
    @DisplayName("세션 만료(유휴, 최대 중 이른 시각)가 5분 안이면 새 JWT 만료가 세션 만료에서 잘린다")
    void clampsToSessionExpiry() throws Exception {
        Instant idle = NOW.plus(Duration.ofMinutes(2));
        Instant absolute = NOW.plus(Duration.ofMinutes(3));
        Login login = login(absolute.minus(Duration.ofDays(30)), idle, absolute);

        HttpResponse<String> idleClamped = switchTo(bearer(login, login.profile(), 1), profileBody(login.profile().toString()));
        jdbc.update("UPDATE member_sessions SET idle_expires_at = ? WHERE id = ?", ts(NOW.plus(Duration.ofDays(1))), login.session());
        HttpResponse<String> absoluteClamped = switchTo(bearer(login, login.profile(), 1), profileBody(login.profile().toString()));

        assertThat(idleClamped.statusCode()).as("상태 코드").isEqualTo(200);
        assertThat(expiresAt(idleClamped)).as("유휴 만료에서 잘림").isEqualTo(idle);
        assertThat(absoluteClamped.statusCode()).as("상태 코드").isEqualTo(200);
        assertThat(expiresAt(absoluteClamped)).as("최대 만료에서 잘림").isEqualTo(absolute);
    }

    @Test
    @DisplayName("JWT의 sid 세션이 폐기됐으면 401 SESSION_UNAVAILABLE, 세션 행은 그대로")
    void rejectsRevokedSession() throws Exception {
        Login login = login();
        jdbc.update("UPDATE member_sessions SET revoked_at = ?, revoke_reason = 'LOGOUT' WHERE id = ?", ts(NOW.minus(Duration.ofMinutes(1))), login.session());
        Map<String, Object> before = sessionRow(login);

        HttpResponse<String> res = switchTo(bearer(login, login.profile(), 1), profileBody(login.profile().toString()));

        assertError(res, 401, "SESSION_UNAVAILABLE");
        assertThat(sessionRow(login)).as("세션 행").isEqualTo(before);
    }

    /**
     * 해석기가 토큰을 확인한 뒤 서비스가 계정을 읽기 전에 auth_version이 올라간 경우. HTTP로는 그 사이에 끼어들 수 없어 서비스를 직접 부른다.
     * 해석기가 넘긴 버전(2)과 계정의 현재 값(3)이 다르면 발급하지 않는다(PR #42 리뷰).
     */
    @Test
    @DisplayName("확인한 토큰의 auth_version과 계정의 현재 값이 다르면 발급하지 않고 401 SESSION_UNAVAILABLE")
    void rejectsWhenAuthVersionChangedAfterResolve() {
        Login login = login();
        jdbc.update("UPDATE accounts SET auth_version = 3 WHERE id = ?", login.account());

        ApiException rejected = catchThrowableOfType(ApiException.class,
                () -> memberSessionService.switchProfile(login.account(), login.session(), 2L, login.profile()));

        assertThat(rejected).isNotNull();
        assertThat(rejected.code()).isEqualTo("SESSION_UNAVAILABLE");
    }

    /**
     * 세션은 살아 있지만 다른 계정의 것인 경우. 서명된 토큰에서는 sid와 sub가 어긋나지 않아 HTTP로 만들 수 없으므로 서비스를 직접 부른다.
     * 근거: plasurf-docs 611036d "다른 계정의 세션이면 401 SESSION_UNAVAILABLE"(PR #42 리뷰)
     */
    @Test
    @DisplayName("사용 가능한 세션이라도 다른 계정의 세션이면 발급하지 않고 401 SESSION_UNAVAILABLE")
    void rejectsSessionOfAnotherAccount() {
        Login owner = login();
        Login other = login();
        Map<String, Object> before = sessionRow(owner);

        ApiException rejected = catchThrowableOfType(ApiException.class,
                () -> memberSessionService.switchProfile(other.account(), owner.session(), 1L, other.profile()));

        assertThat(rejected).isNotNull();
        assertThat(rejected.code()).isEqualTo("SESSION_UNAVAILABLE");
        assertThat(sessionRow(owner)).as("세션 행").isEqualTo(before);
    }

    /** 만료 시각 정각부터 발급할 수 없다(MemberSession.isUsableAt). 경계로 정각을 쓴다. */
    @Test
    @DisplayName("유휴 만료나 최대 만료 정각이 됐으면 401 SESSION_UNAVAILABLE")
    void rejectsExpiredSession() throws Exception {
        Login idleExpired = login(NOW.minus(Duration.ofDays(7)), NOW, NOW.plus(Duration.ofDays(23)));
        Login absoluteExpired = login(NOW.minus(Duration.ofDays(30)), NOW.plus(Duration.ofDays(1)), NOW);

        assertError(switchTo(bearer(idleExpired, idleExpired.profile(), 1), profileBody(idleExpired.profile().toString())), 401, "SESSION_UNAVAILABLE");
        assertError(switchTo(bearer(absoluteExpired, absoluteExpired.profile(), 1), profileBody(absoluteExpired.profile().toString())),
                401, "SESSION_UNAVAILABLE");
    }

    @Test
    @DisplayName("JWT의 sid 세션 행이 없으면 401 SESSION_UNAVAILABLE")
    void rejectsMissingSession() throws Exception {
        Login login = login();
        String token = issuer.issue(login.account(), UUID.randomUUID(), login.profile(), 1, NOW, NOW.plus(Duration.ofDays(1))).value();

        assertError(switchTo("Bearer " + token, profileBody(login.profile().toString())), 401, "SESSION_UNAVAILABLE");
    }

    @Test
    @DisplayName("다른 계정의 프로필이면 활성이든 삭제됐든 404 NOT_FOUND")
    void rejectsForeignProfile() throws Exception {
        Login login = login();
        UUID other = insertAccount("ACTIVE");
        UUID foreign = insertProfile(other, true, "ACTIVE");
        UUID foreignDeleted = insertProfile(other, false, "DELETED");

        assertError(switchTo(bearer(login, login.profile(), 1), profileBody(foreign.toString())), 404, "NOT_FOUND");
        assertError(switchTo(bearer(login, login.profile(), 1), profileBody(foreignDeleted.toString())), 404, "NOT_FOUND");
    }

    @Test
    @DisplayName("없는 프로필이면 404 NOT_FOUND")
    void rejectsMissingProfile() throws Exception {
        Login login = login();

        assertError(switchTo(bearer(login, login.profile(), 1), profileBody(UUID.randomUUID().toString())), 404, "NOT_FOUND");
    }

    @Test
    @DisplayName("내 삭제된 프로필이면 409 PROFILE_UNAVAILABLE")
    void rejectsDeletedProfile() throws Exception {
        Login login = login();
        UUID deleted = insertProfile(login.account(), false, "DELETED");

        assertError(switchTo(bearer(login, login.profile(), 1), profileBody(deleted.toString())), 409, "PROFILE_UNAVAILABLE");
    }

    @Test
    @DisplayName("본문이 없거나 profileId가 없거나 null이거나 정규 UUID 문자열이 아니면 400 VALIDATION_FAILED")
    void rejectsInvalidBody() throws Exception {
        Login login = login();
        String bearer = bearer(login, login.profile(), 1);
        String base64 = "fohJQpM+QLankbjqWyeqCg==";

        assertError(switchTo(bearer, null), 400, "VALIDATION_FAILED");
        assertError(switchTo(bearer, "{}"), 400, "VALIDATION_FAILED");
        assertError(switchTo(bearer, "{\"profileId\": null}"), 400, "VALIDATION_FAILED");
        assertError(switchTo(bearer, profileBody("not-a-uuid")), 400, "VALIDATION_FAILED");
        assertError(switchTo(bearer, profileBody(base64)), 400, "VALIDATION_FAILED");
        assertError(switchTo(bearer, "{\"profileId\": 123}"), 400, "VALIDATION_FAILED");
    }

    @Test
    @DisplayName("Authorization 헤더가 없으면 본문이 틀려도 401 AUTHENTICATION_REQUIRED")
    void rejectsMissingToken() throws Exception {
        Login login = login();

        assertError(switchTo(null, profileBody(login.profile().toString())), 401, "AUTHENTICATION_REQUIRED");
        assertError(switchTo(null, "{}"), 401, "AUTHENTICATION_REQUIRED");
    }

    private record Login(UUID account, UUID profile, UUID session) {
    }

    /** 하루 전에 로그인한 세션: 유휴 만료 6일 뒤, 최대 만료 29일 뒤. */
    private Login login() {
        return login(NOW.minus(Duration.ofDays(1)), NOW.plus(Duration.ofDays(6)), NOW.plus(Duration.ofDays(29)));
    }

    /** 세션과 활성 갱신 토큰을 넣는다. 갱신 토큰은 전환이 바꾸지 않는지 보려고 넣는다. */
    private Login login(Instant createdAt, Instant idleExpiresAt, Instant absoluteExpiresAt) {
        UUID account = insertAccount("ACTIVE");
        UUID profile = insertProfile(account, true, "ACTIVE");
        UUID session = UUID.randomUUID();
        jdbc.update("INSERT INTO member_sessions (id, account_id, created_at, last_seen_at, idle_expires_at, absolute_expires_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", session, account, ts(createdAt), ts(createdAt), ts(idleExpiresAt), ts(absoluteExpiresAt));
        Instant expiresAt = idleExpiresAt.isBefore(absoluteExpiresAt) ? idleExpiresAt : absoluteExpiresAt;
        jdbc.update("INSERT INTO member_refresh_tokens (id, session_id, token_hash, status, issued_at, expires_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                UUID.randomUUID(), session, RandomToken.generate().hash(), ts(createdAt), ts(expiresAt));
        return new Login(account, profile, session);
    }

    /** 이 세션에서 발급된 것과 같은 Access JWT. 세션 만료와 상관없이 5분짜리로 만든다(전환 쪽 판단만 보려고). */
    private String bearer(Login login, UUID profile, long authVersion) {
        return "Bearer " + issuer.issue(login.account(), login.session(), profile, authVersion, NOW, NOW.plus(Duration.ofDays(1))).value();
    }

    private HttpResponse<String> switchTo(String authorization, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + SWITCH))
                .header("Content-Type", "application/json")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** 이 Access JWT로 내 계정을 조회해 현재 프로필을 돌려준다. 조회가 실패하면 상태 코드만 실패 출력에 남긴다. */
    private String meProfile(String accessToken) throws Exception {
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me/account"))
                .header("Authorization", "Bearer " + accessToken).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as("내 계정 조회 상태 코드").isEqualTo(200);
        return json.readTree(res.body()).get("profileId").asString();
    }

    private Instant expiresAt(HttpResponse<String> res) {
        return Instant.parse(json.readTree(res.body()).get("expiresAt").asString());
    }

    private static String profileBody(String profileId) {
        return "{\"profileId\": \"" + profileId + "\"}";
    }

    private Map<String, Object> sessionRow(Login login) {
        return jdbc.queryForMap("SELECT last_seen_at, idle_expires_at, absolute_expires_at, revoked_at, revoke_reason FROM member_sessions WHERE id = ?",
                login.session());
    }

    /** token_hash는 바이트 배열이라 Map 비교에서 내용이 아닌 참조로 비교된다. 행 ID로 같은 행인지 본다. */
    private List<Map<String, Object>> tokenRows(Login login) {
        return jdbc.queryForList("SELECT id, status, issued_at, expires_at, consumed_at, replaced_by_id FROM member_refresh_tokens "
                + "WHERE session_id = ? ORDER BY id", login.session());
    }

    /** 본문은 code만 본다(토큰이 실패 출력에 나오지 않게). 실패에도 Set-Cookie가 없다. */
    private void assertError(HttpResponse<String> res, int status, String code) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        assertThat(json.readTree(res.body()).get("code").asString()).as("오류 코드").isEqualTo(code);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
        assertThat(res.headers().allValues("Set-Cookie").size()).as("Set-Cookie 없음").isZero();
    }

    private UUID insertAccount(String status) {
        UUID id = UUID.randomUUID();
        boolean active = status.equals("ACTIVE");
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, withdrawal_requested_at, purge_after, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                id, id + "@example.com", ts(NOW), status, active ? null : ts(NOW), active ? null : ts(NOW.plus(Duration.ofDays(30))), ts(NOW), ts(NOW));
        return id;
    }

    private UUID insertProfile(UUID account, boolean isDefault, String status) {
        UUID id = UUID.randomUUID();
        boolean active = status.equals("ACTIVE");
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, deleted_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, account, status, isDefault, active ? "u" + id.toString().substring(0, 8) : null, active ? "PUBLIC" : null,
                active ? null : ts(NOW), ts(NOW), ts(NOW));
        return id;
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        jdbc.update("DELETE FROM member_refresh_tokens");
        jdbc.update("DELETE FROM member_sessions");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM accounts");
    }
}
