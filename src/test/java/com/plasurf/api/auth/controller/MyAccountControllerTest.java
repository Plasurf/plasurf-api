package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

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
 * 회원 Access JWT를 받는 첫 API. 토큰 검증 세부(서명, 알고리즘, 클레임)는 AccessTokenVerifierTest, 계정과 프로필 판단은 MemberStateTest가 본다.
 * 여기서는 HTTP 응답(상태, 코드, 헤더, 본문)과 DB 상태를 실제로 읽는지 확인한다.
 * 기준: plasurf-docs design/api/authentication.md "내 계정 조회", "세션 사용 규칙",
 *       design/api/openapi/member/authentication.yaml getMyAccount, MemberAccount,
 *       design/authentication.md "회원 세션과 갱신" 요청별 확인 표, design/api/README.md "세션 오류와 재시도"(plasurf-docs PR #4)
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "plasurf.allowed-origins=" + MyAccountControllerTest.ORIGIN)
@Import({PostgresTestDatabase.class, MyAccountControllerTest.TestBeans.class})
@DisplayName("내 계정 조회 API")
class MyAccountControllerTest {

    static final String ORIGIN = "http://web.test";
    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String ME = "/api/v1/me/account";
    private static final String EMAIL = "surfer@example.com";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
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
    @DisplayName("가입 완료로 받은 토큰으로 200 { id, email, defaultProfileId, profileId, linkedProviders, hasPassword }, 캐시 금지")
    void readsAccountWithSignupToken() throws Exception {
        JsonNode signup = signUp();

        HttpResponse<String> res = get("Bearer " + signup.get("accessToken").asString());

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
        JsonNode body = json.readTree(res.body());
        assertThat(body.propertyNames()).as("응답 필드")
                .containsExactlyInAnyOrder("id", "email", "defaultProfileId", "profileId", "linkedProviders", "hasPassword");
        assertThat(body.get("id").asString()).isEqualTo(signup.get("accountId").asString());
        assertThat(body.get("email").asString()).as("이메일").isEqualTo(EMAIL);
        assertThat(body.get("defaultProfileId").asString()).isEqualTo(signup.get("profileId").asString());
        assertThat(body.get("profileId").asString()).isEqualTo(signup.get("profileId").asString());
        assertThat(body.get("linkedProviders").isArray()).isTrue();
        assertThat(body.get("linkedProviders")).isEmpty();
        assertThat(body.get("hasPassword").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("현재 프로필이 기본이 아니면 둘을 따로 주고, 연결된 공급자를 이름순으로 담는다. 비밀번호가 없으면 false")
    void readsLinkedProvidersAndCurrentProfile() throws Exception {
        UUID account = insertAccount("ACTIVE");
        UUID defaultProfile = insertProfile(account, true, "ACTIVE");
        UUID second = insertProfile(account, false, "ACTIVE");
        insertOAuth(account, "kakao");
        insertOAuth(account, "google");

        HttpResponse<String> res = get(bearer(account, second, 1));

        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        JsonNode body = json.readTree(res.body());
        assertThat(body.get("defaultProfileId").asString()).isEqualTo(defaultProfile.toString());
        assertThat(body.get("profileId").asString()).isEqualTo(second.toString());
        assertThat(body.get("linkedProviders").valueStream().map(JsonNode::asString).toList()).as("공급자 이름순").containsExactly("google", "kakao");
        assertThat(body.get("hasPassword").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("헤더가 없거나 Bearer가 아니거나 형식이 틀리면 401 AUTHENTICATION_REQUIRED")
    void rejectsMissingOrMalformedHeader() throws Exception {
        UUID account = insertAccount("ACTIVE");
        String token = bearer(account, insertProfile(account, true, "ACTIVE"), 1).substring("Bearer ".length());

        assertError(get(null), 401, "AUTHENTICATION_REQUIRED");
        assertError(get("Basic " + token), 401, "AUTHENTICATION_REQUIRED");
        assertError(get("Bearer"), 401, "AUTHENTICATION_REQUIRED");
        assertError(get("Bearer not.a.jwt"), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    @DisplayName("만료된 토큰은 401 ACCESS_TOKEN_EXPIRED")
    void rejectsExpired() throws Exception {
        UUID account = insertAccount("ACTIVE");
        UUID profile = insertProfile(account, true, "ACTIVE");
        String expired = issuer.issue(account, UUID.randomUUID(), profile, 1, NOW.minus(Duration.ofMinutes(5)), NOW.plus(Duration.ofDays(1))).value();

        assertError(get("Bearer " + expired), 401, "ACCESS_TOKEN_EXPIRED");
    }

    @Test
    @DisplayName("계정이 없으면 401 AUTHENTICATION_REQUIRED")
    void rejectsMissingAccount() throws Exception {
        assertError(get(bearer(UUID.randomUUID(), UUID.randomUUID(), 1)), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    @DisplayName("탈퇴 예약 계정이거나 인증 버전이 바뀌었으면 401 SESSION_UNAVAILABLE")
    void rejectsInactiveAccountOrOldAuthVersion() throws Exception {
        UUID pending = insertAccount("WITHDRAWAL_PENDING");
        UUID active = insertAccount("ACTIVE");
        UUID activeProfile = insertProfile(active, true, "ACTIVE");
        jdbc.update("UPDATE accounts SET auth_version = 2 WHERE id = ?", active);

        assertError(get(bearer(pending, insertProfile(pending, true, "ACTIVE"), 1)), 401, "SESSION_UNAVAILABLE");
        assertError(get(bearer(active, activeProfile, 1)), 401, "SESSION_UNAVAILABLE");
    }

    @Test
    @DisplayName("토큰 프로필이 내 삭제된 프로필이면 409 PROFILE_UNAVAILABLE, 다른 계정 것이면 401 AUTHENTICATION_REQUIRED")
    void rejectsDeletedOrForeignProfile() throws Exception {
        UUID account = insertAccount("ACTIVE");
        insertProfile(account, true, "ACTIVE");
        UUID deleted = insertProfile(account, false, "DELETED");
        UUID other = insertAccount("ACTIVE");
        UUID foreign = insertProfile(other, true, "ACTIVE");

        assertError(get(bearer(account, deleted, 1)), 409, "PROFILE_UNAVAILABLE");
        assertError(get(bearer(account, foreign, 1)), 401, "AUTHENTICATION_REQUIRED");
    }

    /** 가입 완료 API를 거쳐 실제로 발급된 응답. 동의 문서와 이메일 확인을 마친 가입 세션을 미리 넣는다. */
    private JsonNode signUp() throws Exception {
        owner.update("INSERT INTO consent_document_versions (consent_code, version, title, content_key, content_hash, published_at, effective_at) "
                + "VALUES ('TERMS', '2026-12', '이용약관', 'terms/2026-12', '\\x00', ?, ?)", ts(NOW.minusSeconds(60)), ts(NOW.minusSeconds(60)));
        RandomToken token = RandomToken.generate();
        UUID sessionId = jdbc.queryForObject("INSERT INTO signup_sessions (id, session_token_hash, created_at, expires_at) "
                        + "VALUES (uuidv7(), ?, ?, ?) RETURNING id", UUID.class,
                token.hash(), ts(NOW.minus(Duration.ofMinutes(20))), ts(NOW.plus(Duration.ofMinutes(10))));
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, secret_digest, send_status, "
                        + "send_deadline_at, accepted_at, issued_at, expires_at, verified_at) "
                        + "VALUES (uuidv7(), 'SIGNUP', 'SIGNUP_SESSION', ?, ?, '\\x00', 'ACCEPTED', ?, ?, ?, ?, ?)",
                sessionId, EMAIL, ts(NOW.minus(Duration.ofMinutes(15))), ts(NOW.minus(Duration.ofMinutes(15))),
                ts(NOW.minus(Duration.ofMinutes(15))), ts(NOW.minus(Duration.ofMinutes(5))), ts(NOW.minus(Duration.ofMinutes(3))));
        String body = json.writeValueAsString(Map.of("username", "surfer", "password", "correct horse battery",
                "consents", List.of(Map.of("code", "TERMS", "version", "2026-12"))));
        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/signup-sessions/current/complete"))
                .header("Origin", ORIGIN)
                .header("Content-Type", "application/json")
                .header("Cookie", "plasurf_signup=" + token.value())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as("가입 완료 상태 코드").isEqualTo(201);
        return json.readTree(res.body());
    }

    private HttpResponse<String> get(String authorization) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + ME)).GET();
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String bearer(UUID account, UUID profile, long authVersion) {
        return "Bearer " + issuer.issue(account, UUID.randomUUID(), profile, authVersion, NOW, NOW.plus(Duration.ofDays(1))).value();
    }

    /** 실패해도 응답 본문이 찍히지 않게 고정 설명을 쓴다(PR #30 리뷰). */
    private void assertError(HttpResponse<String> res, int status, String code) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        assertThat(json.readTree(res.body()).get("code").asString()).as("오류 코드").isEqualTo(code);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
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

    private void insertOAuth(UUID account, String provider) {
        jdbc.update("INSERT INTO oauth_identities (id, account_id, provider, provider_subject, linked_at) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID(), account, provider, UUID.randomUUID().toString(), ts(NOW));
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        jdbc.update("DELETE FROM oauth_identities");
        jdbc.update("DELETE FROM member_refresh_tokens");
        jdbc.update("DELETE FROM member_sessions");
        jdbc.update("DELETE FROM password_credentials");
        jdbc.update("DELETE FROM account_consents");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM accounts");
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM signup_sessions");
        owner.update("DELETE FROM consent_document_versions");
    }
}
