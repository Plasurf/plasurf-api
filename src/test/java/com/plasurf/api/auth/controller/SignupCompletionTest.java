package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.support.ConsentDocumentFixtures;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * 가입 완료 엔드포인트의 HTTP 계약(응답 본문, 쿠키, 헤더, 출처, 형식 오류)과 발급한 Access JWT를 확인한다.
 * 사용자명, 비밀번호, 동의, 확인 결과, 동시 완료 규칙은 SignupCompletionServiceTest가 본다.
 * 기준: plasurf-docs design/api/openapi/member/signup.yaml completeSignup, SignupResult(AccessSession + accountId),
 *       design/api/authentication.md "가입 완료", design/authentication.md "회원 세션과 갱신",
 *       infrastructure/deployment.md "쿠키와 요청 출처 검증", design/api/README.md "기본 주소와 인증"(쿠키 이름)
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "plasurf.allowed-origins=" + SignupCompletionTest.ORIGIN)
@Import({PostgresTestDatabase.class, SignupCompletionTest.TestBeans.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("가입 완료 API")
class SignupCompletionTest {

    static final String ORIGIN = "http://web.test";
    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String COMPLETE = "/api/v1/signup-sessions/current/complete";
    private static final String EMAIL = "surfer@example.com";
    private static final String PASSWORD = "correct horse battery";
    private static final String SUBJECT = "kakao-subject-7f3a91";

    @Value("${local.server.port}")
    int port;

    @Value("${plasurf.access-token-signing-key}")
    String signingKey;

    @Autowired
    JdbcTemplate jdbc;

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
        ConsentDocumentFixtures.insertRequired(owner, NOW.minusSeconds(60));
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("201 { accountId, profileId, accessToken, expiresAt }, 캐시 금지, 갱신 쿠키 발급과 가입 쿠키 제거")
    void completes() throws Exception {
        HttpResponse<String> res = complete(insertVerifiedSession(), body("surfer", PASSWORD));

        assertThat(res.statusCode()).isEqualTo(201);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
        JsonNode result = json.readTree(res.body());
        assertThat(result.propertyNames()).containsExactlyInAnyOrder("accountId", "profileId", "accessToken", "expiresAt");
        assertThat(result.get("expiresAt").asString()).isEqualTo("2026-12-10T03:05:00Z");

        List<String> cookies = res.headers().allValues("Set-Cookie");
        assertThat(cookies).hasSize(2);
        assertThat(cookies).anySatisfy(cookie -> assertThat(cookie).startsWith("plasurf_signup=;")
                .contains("Max-Age=0", "Path=/api/v1", "Secure", "HttpOnly", "SameSite=Lax"));
        String refresh = cookies.stream().filter(cookie -> cookie.startsWith("plasurf_refresh=")).findFirst().orElseThrow();
        // 만료는 세션의 이른 만료(유휴 7일). Domain은 생략한다.
        assertThat(refresh).contains("Max-Age=604800", "Path=/api/v1", "Secure", "HttpOnly", "SameSite=Lax").doesNotContain("Domain");
        String refreshToken = refresh.substring("plasurf_refresh=".length(), refresh.indexOf(';'));
        assertThat(jdbc.queryForObject("SELECT token_hash FROM member_refresh_tokens WHERE status = 'ACTIVE'", byte[].class))
                .isEqualTo(RandomToken.hashOf(refreshToken));
    }

    @Test
    @DisplayName("Access JWT는 HS256 서명이 맞고 계정, 세션, 기본 프로필, 인증 버전, 발급자, 대상, 5분 만료를 담는다")
    void issuesAccessToken() throws Exception {
        JsonNode result = json.readTree(complete(insertVerifiedSession(), body("surfer", PASSWORD)).body());

        SignedJWT jwt = SignedJWT.parse(result.get("accessToken").asString());
        assertThat(jwt.verify(new MACVerifier(signingKey.getBytes(StandardCharsets.UTF_8)))).isTrue();
        JWTClaimsSet claims = jwt.getJWTClaimsSet();
        assertThat(claims.getSubject()).isEqualTo(result.get("accountId").asString());
        assertThat(claims.getStringClaim("profile_id")).isEqualTo(result.get("profileId").asString());
        assertThat(claims.getStringClaim("sid")).isEqualTo(jdbc.queryForObject("SELECT id FROM member_sessions", UUID.class).toString());
        assertThat(claims.getLongClaim("auth_version")).isEqualTo(1L);
        assertThat(claims.getIssuer()).isEqualTo("https://api.plasurf.com");
        assertThat(claims.getAudience()).containsExactly("plasurf-member");
        assertThat(claims.getIssueTime()).isEqualTo(Date.from(NOW));
        assertThat(claims.getExpirationTime()).isEqualTo(Date.from(NOW.plus(Duration.ofMinutes(5))));
    }

    @Test
    @DisplayName("사용자명과 비밀번호 오류는 fieldErrors에 필드와 코드를 담는다")
    void fieldErrors() throws Exception {
        String token = insertVerifiedSession();

        assertFieldError(complete(token, body("Admin", PASSWORD)), "USERNAME_INVALID", "username", "RESERVED");
        assertFieldError(complete(token, body("surfer", "a".repeat(9))), "PASSWORD_INVALID", "password", "TOO_SHORT");
    }

    @Test
    @DisplayName("409로 실패하면 쿠키를 바꾸지 않고 같은 가입 쿠키로 다시 시도할 수 있다")
    void failureKeepsCookies() throws Exception {
        String token = insertVerifiedSession();
        insertAccount(EMAIL);

        HttpResponse<String> res = complete(token, body("surfer", PASSWORD));

        assertError(res, 409, "SIGNUP_EMAIL_IN_USE");
        assertThat(res.headers().allValues("Set-Cookie")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member_sessions", Integer.class)).isZero();
    }

    /**
     * 가설: 제출한 목록을 DTO에서 집합으로 합치면 같은 항목을 두 번 보낸 요청이 통과한다. JSON 배열 그대로 비교하는지 HTTP로 본다.
     * 근거: design/api/authentication.md "가입 완료" (누락, 중복, 추가 코드, 달라진 버전은 409, 배열 순서는 비교하지 않는다)
     */
    @Test
    @DisplayName("같은 동의를 두 번 보내거나 위치정보 동의를 더 보내면 409 SIGNUP_CONSENTS_CHANGED이고 계정 없이 가입 세션이 남는다")
    void rejectsDuplicateAndExtraConsents() throws Exception {
        String token = insertVerifiedSession();
        ConsentDocumentFixtures.insert(owner, "locationInformation", ConsentDocumentFixtures.VERSION, NOW.minusSeconds(60));

        for (List<String> codes : List.of(
                List.of("termsOfService", "termsOfService", "privacy"),
                List.of("termsOfService", "privacy", "locationInformation"))) {
            HttpResponse<String> res = complete(token, bodyWithConsents(codes));

            assertError(res, 409, "SIGNUP_CONSENTS_CHANGED");
            assertThat(res.headers().allValues("Set-Cookie")).isEmpty();
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT consumed_at FROM signup_sessions", Timestamp.class)).isNull();
    }

    @Test
    @DisplayName("동의의 배열 순서를 바꿔 보내도 201이고 동의 이력은 두 행이다")
    void acceptsAnyConsentOrder() throws Exception {
        HttpResponse<String> res = complete(insertVerifiedSession(), bodyWithConsents(List.of("privacy", "termsOfService")));

        assertThat(res.statusCode()).isEqualTo(201);
        assertThat(jdbc.queryForList("SELECT consent_code FROM account_consents ORDER BY 1", String.class))
                .containsExactly("privacy", "termsOfService");
    }

    /** 기준: design/api/authentication.md "가입 완료 조건" (필수 동의 문서가 빠지면 계정을 만들지 않고 503, 가입 세션과 이메일 확인 유지) */
    @Test
    @DisplayName("필수 동의 문서가 없으면 503 SERVICE_UNAVAILABLE이고 계정과 쿠키를 만들지 않으며 문서를 넣으면 같은 쿠키로 가입한다")
    void missingConsentDocuments() throws Exception {
        String token = insertVerifiedSession();
        owner.update("DELETE FROM consent_document_versions");

        // 가입 화면이 받은 필수 동의 목록이 비어 있으면 빈 목록을 제출한다.
        HttpResponse<String> res = complete(token,
                "{\"username\":\"surfer\",\"password\":\"" + PASSWORD + "\",\"consents\":[]}");

        assertError(res, 503, "SERVICE_UNAVAILABLE");
        assertThat(res.headers().allValues("Set-Cookie")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isZero();
        ConsentDocumentFixtures.insertRequired(owner, NOW.minusSeconds(60));
        assertThat(complete(token, body("surfer", PASSWORD)).statusCode()).isEqualTo(201);
    }

    /**
     * 가설: 쓰기 전에만 확인하면, 확인한 뒤 다른 프로필이 이름을 썼다가 예약을 남기고 돌려준 경우 가입이 제한 중인 이름을 얻는다.
     * 근거: design/data-model.md profile_username_reservations (같은 이름의 확인, 사용, 반환을 직렬화한다)
     */
    @Test
    @DisplayName("고유 인덱스를 기다리는 사이 다른 프로필이 그 이름을 예약하고 돌려주면 409이고 아무것도 남지 않으며 같은 쿠키로 다른 이름은 된다")
    void usernameReservedWhileWaiting() throws Exception {
        String token = insertVerifiedSession();
        UUID other = insertProfile("other@example.com", "old_name");
        HttpResponse<String> res;
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (HeldLock held = HeldLock.on("UPDATE profiles SET username = 'brief' WHERE id = '" + other + "'")) {
            Future<HttpResponse<String>> waiting = pool.submit(() -> complete(token, body("brief", PASSWORD)));
            held.awaitWaiters(1);
            held.execute("INSERT INTO profile_username_reservations VALUES ('brief', '" + NOW.plus(Duration.ofDays(30)) + "')");
            held.execute("UPDATE profiles SET username = 'old_name' WHERE id = '" + other + "'");
            held.commit();
            res = waiting.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertError(res, 409, "USERNAME_UNAVAILABLE");
        assertThat(res.headers().allValues("Set-Cookie")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profiles", Integer.class)).isEqualTo(1);
        for (String table : List.of("account_consents", "password_credentials", "member_sessions", "member_refresh_tokens")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
        }
        assertThat(complete(token, body("surfer", PASSWORD)).statusCode()).isEqualTo(201);
    }

    /** 가설: 닉네임의 짝 없는 서로게이트를 거르지 않으면 가입이 통과해 다른 값으로 저장되거나 500이 된다. 근거: policies/product-policy.md "공통 입력 기준" */
    @Test
    @DisplayName("닉네임에 짝 없는 서로게이트가 있으면 400 VALIDATION_FAILED이고 아무것도 저장하지 않으며 같은 쿠키로 다시 완료할 수 있다")
    void nicknameWithLoneSurrogate() throws Exception {
        String token = insertVerifiedSession();

        for (String nickname : List.of("a\\ud800b", "\\udc00", "\\ud83c")) {
            assertError(complete(token, withNickname(nickname)), 400, "VALIDATION_FAILED");
        }

        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profiles", Integer.class)).isZero();
        assertThat(complete(token, body("surfer", PASSWORD)).statusCode()).isEqualTo(201);
    }

    /** 근거: policies/product-policy.md "공통 입력 기준" (이모지 같은 보충 평면 문자는 허용한다) */
    @Test
    @DisplayName("닉네임의 이모지(짝이 맞는 서로게이트 쌍)는 그대로 저장한다")
    void nicknameWithEmoji() throws Exception {
        HttpResponse<String> res = complete(insertVerifiedSession(), withNickname("서퍼\\ud83c\\udf0a"));

        assertThat(res.statusCode()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT nickname FROM profiles", String.class)).isEqualTo("서퍼\uD83C\uDF0A");
    }

    /** 기준: design/api/authentication.md "가입 완료", "내 계정 조회", openapi member/signup.yaml completeSignup */
    @Nested
    @DisplayName("소셜 가입")
    class Social {

        @Test
        @DisplayName("비밀번호를 빼거나 null로 보내면 201이고, 내 계정은 hasPassword=false와 연결한 공급자를 돌려준다")
        void completesWithoutPassword(CapturedOutput output) throws Exception {
            String token = insertSocialSession();
            LogCheck logs = LogCheck.fromNow(output);

            HttpResponse<String> res = complete(token, "{\"username\":\"surfer\",\"password\":null,\"consents\":" + consentsJson() + "}");

            assertThat(res.statusCode()).isEqualTo(201);
            JsonNode result = json.readTree(res.body());
            assertThat(result.propertyNames()).containsExactlyInAnyOrder("accountId", "profileId", "accessToken", "expiresAt");
            assertThat(res.headers().allValues("Set-Cookie")).hasSize(2);
            HttpResponse<String> me = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me/account"))
                    .header("Authorization", "Bearer " + result.get("accessToken").asString())
                    .timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(me.statusCode()).isEqualTo(200);
            JsonNode account = json.readTree(me.body());
            assertThat(account.get("hasPassword").asBoolean()).isFalse();
            assertThat(account.get("linkedProviders").valueStream().map(JsonNode::asString).toList()).containsExactly("kakao");
            logs.lacks("외부 식별자", SUBJECT).lacks("이메일", EMAIL);
        }

        @Test
        @DisplayName("소셜 가입에 password가 있으면 400 VALIDATION_FAILED이고 fieldErrors가 없다")
        void rejectsPassword() throws Exception {
            String token = insertSocialSession();

            for (String password : List.of(PASSWORD, "")) {
                HttpResponse<String> res = complete(token, body("surfer", password));

                assertError(res, 400, "VALIDATION_FAILED");
                assertThat(json.readTree(res.body()).has("fieldErrors")).isFalse();
                assertThat(res.headers().allValues("Set-Cookie")).isEmpty();
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isZero();
        }

        @Test
        @DisplayName("이미 연결된 식별자면 409 SIGNUP_SOCIAL_IDENTITY_IN_USE이고 쿠키를 바꾸지 않는다")
        void identityInUse(CapturedOutput output) throws Exception {
            UUID accountId = UUID.randomUUID();
            insertAccount(accountId, "other@example.com");
            jdbc.update("INSERT INTO oauth_identities (id, account_id, provider, provider_subject, linked_at) "
                    + "VALUES (uuidv7(), ?, 'kakao', ?, ?)", accountId, SUBJECT, ts(NOW));
            String token = insertSocialSession();
            LogCheck logs = LogCheck.fromNow(output);

            HttpResponse<String> res = complete(token, "{\"username\":\"surfer\",\"consents\":" + consentsJson() + "}");

            assertError(res, 409, "SIGNUP_SOCIAL_IDENTITY_IN_USE");
            assertThat(res.headers().allValues("Set-Cookie")).isEmpty();
            logs.lacks("외부 식별자", SUBJECT).lacks("이메일", EMAIL);
        }

        private String insertSocialSession() {
            String token = insertVerifiedSession();
            jdbc.update("UPDATE signup_sessions SET provider = 'kakao', provider_subject = ? WHERE session_token_hash = ?",
                    SUBJECT, RandomToken.hashOf(token));
            return token;
        }
    }

    @Nested
    @DisplayName("요청 거절")
    class Rejections {

        @Test
        @DisplayName("가입 쿠키가 없거나 이미 완료한 세션이면 401 SIGNUP_SESSION_UNAVAILABLE")
        void unavailableSession() throws Exception {
            String token = insertVerifiedSession();
            complete(token, body("surfer", PASSWORD));

            assertError(complete(null, body("surfer2", PASSWORD)), 401, "SIGNUP_SESSION_UNAVAILABLE");
            assertError(complete(token, body("surfer2", PASSWORD)), 401, "SIGNUP_SESSION_UNAVAILABLE");
        }

        @Test
        @DisplayName("Origin이 허용 출처가 아니면 403이고 계정을 만들지 않는다")
        void rejectsOrigin() throws Exception {
            HttpRequest request = request(insertVerifiedSession(), body("surfer", PASSWORD), "http://evil.test");

            HttpResponse<String> res = http.send(request, HttpResponse.BodyHandlers.ofString());

            assertThat(res.statusCode()).isEqualTo(403);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isZero();
        }

        @Test
        @DisplayName("사용자명, 비밀번호, 동의가 빠지거나 문자열이 아니면 400 VALIDATION_FAILED")
        void invalidBody() throws Exception {
            String token = insertVerifiedSession();
            String consents = consentsJson();

            for (String raw : List.of(
                    "{\"password\":\"" + PASSWORD + "\",\"consents\":" + consents + "}",
                    "{\"username\":\"surfer\",\"consents\":" + consents + "}",
                    "{\"username\":\"surfer\",\"password\":null,\"consents\":" + consents + "}",
                    "{\"username\":\"surfer\",\"password\":\"" + PASSWORD + "\"}",
                    "{\"username\":\"surfer\",\"password\":1234567890123,\"consents\":" + consents + "}",
                    "{\"username\":\"surfer\",\"nickname\":7,\"password\":\"" + PASSWORD + "\",\"consents\":" + consents + "}",
                    "{\"username\":\"surfer\",\"password\":\"" + PASSWORD + "\",\"consents\":[{\"code\":\"termsOfService\"}]}")) {
                assertError(complete(token, raw), 400, "VALIDATION_FAILED");
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isZero();
        }
    }

    private HttpResponse<String> complete(String token, String body) throws Exception {
        return http.send(request(token, body, ORIGIN), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String token, String body, String origin) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + COMPLETE))
                .header("Origin", origin)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            builder.header("Cookie", "plasurf_signup=" + token);
        }
        return builder.build();
    }

    private String body(String username, String password) {
        Map<String, Object> body = new HashMap<>();
        body.put("username", username);
        body.put("password", password);
        body.put("consents", ConsentDocumentFixtures.REQUIRED_KEYS.stream()
                .map(key -> Map.of("code", key.consentCode(), "version", key.version()))
                .toList());
        return json.writeValueAsString(body);
    }

    private String bodyWithConsents(List<String> codes) {
        return json.writeValueAsString(Map.of("username", "surfer", "password", PASSWORD, "consents", codes.stream()
                .map(code -> Map.of("code", code, "version", ConsentDocumentFixtures.VERSION))
                .toList()));
    }

    /** 닉네임을 JSON 이스케이프 그대로 넣은 본문. 짝 없는 서로게이트는 Java 문자열로 만들면 직렬화가 바꿀 수 있어 이스케이프로 보낸다. */
    private String withNickname(String escapedNickname) {
        return "{\"username\":\"surfer\",\"nickname\":\"" + escapedNickname + "\",\"password\":\"" + PASSWORD
                + "\",\"consents\":" + consentsJson() + "}";
    }

    private String consentsJson() {
        return json.writeValueAsString(ConsentDocumentFixtures.REQUIRED_KEYS.stream()
                .map(key -> Map.of("code", key.consentCode(), "version", key.version()))
                .toList());
    }

    /** 실패 메시지에 본문을 넣지 않는다. 거절해야 할 가입이 201이면 본문에 액세스 토큰이 있다. */
    private void assertError(HttpResponse<String> res, int status, String code) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        assertThat(json.readTree(res.body()).get("code").asString()).isEqualTo(code);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
    }

    private void assertFieldError(HttpResponse<String> res, String code, String field, String fieldCode) {
        assertError(res, 400, code);
        JsonNode fieldErrors = json.readTree(res.body()).get("fieldErrors");
        assertThat(fieldErrors).hasSize(1);
        assertThat(fieldErrors.get(0).get("field").asString()).isEqualTo(field);
        assertThat(fieldErrors.get(0).get("code").asString()).isEqualTo(fieldCode);
    }

    /** 확인을 마친 이메일이 묶인 가입 세션. 값은 가입 쿠키 토큰이다. */
    private String insertVerifiedSession() {
        RandomToken token = RandomToken.generate();
        UUID sessionId = jdbc.queryForObject("INSERT INTO signup_sessions (id, session_token_hash, created_at, expires_at) "
                        + "VALUES (uuidv7(), ?, ?, ?) RETURNING id", UUID.class,
                token.hash(), ts(NOW.minus(Duration.ofMinutes(20))), ts(NOW.plus(Duration.ofMinutes(10))));
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, secret_digest, send_status, "
                        + "send_deadline_at, accepted_at, issued_at, expires_at, verified_at) "
                        + "VALUES (uuidv7(), 'SIGNUP', 'SIGNUP_SESSION', ?, ?, '\\x00', 'ACCEPTED', ?, ?, ?, ?, ?)",
                sessionId, EMAIL, ts(NOW.minus(Duration.ofMinutes(15))), ts(NOW.minus(Duration.ofMinutes(15))),
                ts(NOW.minus(Duration.ofMinutes(15))), ts(NOW.minus(Duration.ofMinutes(5))), ts(NOW.minus(Duration.ofMinutes(3))));
        return token.value();
    }

    private void insertAccount(String email) {
        insertAccount(UUID.randomUUID(), email);
    }

    private void insertAccount(UUID id, String email) {
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                id, email, ts(NOW), ts(NOW), ts(NOW));
    }

    private UUID insertProfile(String email, String username) {
        UUID accountId = UUID.randomUUID();
        UUID profileId = UUID.randomUUID();
        insertAccount(accountId, email);
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', true, ?, 'PUBLIC', ?, ?)", profileId, accountId, username, ts(NOW), ts(NOW));
        return profileId;
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        jdbc.update("DELETE FROM member_refresh_tokens");
        jdbc.update("DELETE FROM member_sessions");
        jdbc.update("DELETE FROM password_credentials");
        jdbc.update("DELETE FROM oauth_identities");
        jdbc.update("DELETE FROM account_consents");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM profile_username_reservations");
        jdbc.update("DELETE FROM accounts");
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM signup_sessions");
        owner.update("DELETE FROM consent_document_versions");
    }
}
