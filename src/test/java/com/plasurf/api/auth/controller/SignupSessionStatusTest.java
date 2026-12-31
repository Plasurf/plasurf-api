package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.common.web.RequestIdFilter;
import com.plasurf.api.support.ConsentDocumentFixtures;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
 * 가입 진행 상태 조회를 실제 서버와 DB로 확인한다.
 * 기준: plasurf-docs design/api/openapi/member/signup.yaml getSignupStatus, SignupSession, ConsentDocument,
 *       design/api/authentication.md "회원 가입", "가입 진행 상태 조회", design/data-model.md consent_document_versions
 * SignupSessionControllerTest는 가입 세션 시작을 본다. 조회는 준비 데이터(세션 행, 동의 문서)가 달라 나눴다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, SignupSessionStatusTest.FixedClock.class})
@DisplayName("가입 진행 상태 조회")
class SignupSessionStatusTest {

    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String PATH = "/api/v1/signup-sessions/current";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    // 회원 계정은 동의 문서를 읽기만 한다. 준비는 migrate 계정으로 한다.
    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    // 컨테이너를 다른 테스트 클래스와 같이 쓰므로 만든 행을 남기지 않는다.
    @BeforeEach
    void clearBefore() {
        clear();
    }

    @AfterEach
    void clearAfter() {
        clear();
    }

    @Test
    @DisplayName("이메일 가입 세션이면 200, 만료 시각, email 방식, 인증 전 시작 값, 요청 ID, 캐시 금지를 응답한다")
    void returnsEmailSession() throws Exception {
        insertRequired();
        String token = insertSession(null, NOW.plus(Duration.ofMinutes(20)), null);

        HttpResponse<String> res = send(token);

        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode body = json.readTree(res.body());
        assertThat(body.get("expiresAt").asString()).isEqualTo("2026-12-10T03:20:00Z");
        assertThat(body.get("signupMethod").asString()).isEqualTo("email");
        // 문서 스키마가 필수로 정한 필드라 null이어도 빠지면 안 된다.
        assertThat(body.has("email")).isTrue();
        assertThat(body.get("email").isNull()).isTrue();
        assertThat(body.get("emailVerified").asBoolean()).isFalse();
        assertThat(body.has("challenge")).isTrue();
        assertThat(body.get("challenge").isNull()).isTrue();
        assertThat(body.get("requiredConsents").isArray()).isTrue();
        assertThat(res.headers().firstValue(RequestIdFilter.HEADER)).hasValueSatisfying(id -> assertThat(id).startsWith("req_"));
        assertThat(res.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        assertThat(res.headers().allValues("Set-Cookie")).isEmpty();
    }

    @Test
    @DisplayName("공급자가 있는 세션이면 social 방식이다")
    void returnsSocialMethod() throws Exception {
        insertRequired();
        String token = insertSession("kakao", NOW.plus(Duration.ofMinutes(20)), null);

        HttpResponse<String> res = send(token);

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(json.readTree(res.body()).get("signupMethod").asString()).isEqualTo("social");
    }

    /**
     * 기준: data-model.md consent_document_versions ("문서 종류별로 현재 시각까지 적용된 버전 중 effective_at이 가장 늦은 버전"),
     *       "동의 문서 종류" (목록에 있는 코드만 필수), api/authentication.md "가입 진행 상태 조회" (표의 순서로 반환)
     */
    @Test
    @DisplayName("필수 동의는 문서 표의 순서로 종류마다 지금까지 적용된 가장 늦은 버전 하나이고, 미래와 옛 버전, 위치정보 이용약관, 목록에 없는 코드는 빠진다")
    void returnsLatestEffectiveConsents() throws Exception {
        insertConsent("termsOfService", "2026-01-01", "이용약관 (1월)", NOW.minus(Duration.ofDays(300)));
        insertConsent("termsOfService", "2026-11-01", "이용약관 (11월)", NOW.minus(Duration.ofDays(30)));
        insertConsent("termsOfService", "2027-01-01", "이용약관 (내년)", NOW.plus(Duration.ofDays(20)));
        // 경계: 적용 시작이 지금과 같으면 적용 중이다.
        insertConsent("privacy", "v2", "개인정보 수집 및 이용 v2", NOW);
        insertConsent("privacy", "v1", "개인정보 수집 및 이용 v1", NOW.minus(Duration.ofDays(100)));
        // 경계: 지금보다 1마이크로초 뒤면 아직 아니다.
        insertConsent("privacy", "v3", "개인정보 수집 및 이용 v3", NOW.plusNanos(1_000));
        // 위치정보 이용약관은 적용 중이어도 가입 필수가 아니다.
        insertConsent("locationInformation", "v1", "위치정보 이용약관", NOW.minus(Duration.ofDays(1)));
        insertConsent("marketing", "v1", "마케팅", NOW.minus(Duration.ofDays(1)));
        String token = insertSession(null, NOW.plus(Duration.ofMinutes(20)), null);

        JsonNode consents = json.readTree(send(token).body()).get("requiredConsents");

        assertThat(consents.valueStream().map(consent -> consent.get("code").asString()).toList())
                .containsExactly("termsOfService", "privacy");
        assertThat(consents.valueStream().map(consent -> consent.get("version").asString()).toList())
                .containsExactly("2026-11-01", "v2");
        assertThat(consents.get(1).get("title").asString()).isEqualTo("개인정보 수집 및 이용 v2");
        assertThat(consents.get(0).get("documentUrl").asString()).isEqualTo("/legal/termsOfService/2026-11-01");
        assertThat(consents.get(1).get("documentUrl").asString()).isEqualTo("/legal/privacy/v2");
    }

    /** 기준: ConsentDocument.documentUrl은 format: uri-reference. 경로에 쓸 수 없는 글자는 퍼센트 인코딩한다. */
    @Test
    @DisplayName("문서 주소의 코드와 버전은 경로 조각으로 인코딩한다")
    void encodesDocumentUrl() throws Exception {
        insertConsent("termsOfService", "2026 12/a", "이용약관", NOW);
        insertConsent("privacy", "v1", "개인정보 수집 및 이용", NOW);
        String token = insertSession(null, NOW.plus(Duration.ofMinutes(20)), null);

        JsonNode consent = json.readTree(send(token).body()).get("requiredConsents").get(0);

        assertThat(consent.get("version").asString()).isEqualTo("2026 12/a");
        assertThat(consent.get("documentUrl").asString()).isEqualTo("/legal/termsOfService/2026%2012%2Fa");
    }

    @Test
    @DisplayName("위치정보 이용약관이 등록돼 있지 않아도 200이고 필수 동의는 두 개다")
    void worksWithoutLocationTerms() throws Exception {
        insertConsent("termsOfService", "v1", "이용약관", NOW);
        insertConsent("privacy", "v1", "개인정보 수집 및 이용", NOW);
        String token = insertSession(null, NOW.plus(Duration.ofMinutes(20)), null);

        HttpResponse<String> res = send(token);

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(json.readTree(res.body()).get("requiredConsents").valueStream().map(consent -> consent.get("code").asString()).toList())
                .containsExactly("termsOfService", "privacy");
    }

    @Test
    @DisplayName("두 번 불러도 같은 결과를 주고 세션을 바꾸지 않는다")
    void sameResultTwice() throws Exception {
        insertRequired();
        String token = insertSession(null, NOW.plus(Duration.ofMinutes(20)), null);
        var before = jdbc.queryForMap("SELECT expires_at, consumed_at FROM signup_sessions");

        String first = send(token).body();
        String second = send(token).body();

        assertThat(json.readTree(second)).isEqualTo(json.readTree(first));
        assertThat(jdbc.queryForMap("SELECT expires_at, consumed_at FROM signup_sessions")).isEqualTo(before);
    }

    /** 기준: api/authentication.md "가입 진행 상태 조회" 오류 응답, design/data-model.md "동의 문서 종류" */
    @Nested
    @DisplayName("적용 중인 필수 동의 문서가 빠지면 503 SERVICE_UNAVAILABLE이다")
    class MissingDocuments {

        @Test
        @DisplayName("문서가 하나도 없을 때. 문서를 넣으면 같은 쿠키로 200이다")
        void noDocuments() throws Exception {
            String token = insertSession(null, NOW.plus(Duration.ofMinutes(20)), null);

            assertServiceUnavailable(send(token));

            insertRequired();
            assertThat(send(token).statusCode()).isEqualTo(200);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"termsOfService", "privacy"})
        @DisplayName("한 종류가 없을 때")
        void oneMissing(String code) throws Exception {
            insertRequired();
            owner.update("DELETE FROM consent_document_versions WHERE consent_code = ?", code);

            assertServiceUnavailable(send(insertSession(null, NOW.plus(Duration.ofMinutes(20)), null)));
        }

        @Test
        @DisplayName("한 종류가 아직 적용 전일 때")
        void notYetEffective() throws Exception {
            insertRequired();
            owner.update("UPDATE consent_document_versions SET effective_at = ? WHERE consent_code = 'privacy'",
                    Timestamp.from(NOW.plusNanos(1_000)));

            assertServiceUnavailable(send(insertSession(null, NOW.plus(Duration.ofMinutes(20)), null)));
        }

        private void assertServiceUnavailable(HttpResponse<String> res) {
            assertThat(res.statusCode()).isEqualTo(503);
            assertThat(json.readTree(res.body()).get("code").asString()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(res.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        }
    }

    /**
     * 기준: authentication.md "회원 가입" (가입 세션이 없거나 만료·소비된 경우 401 SIGNUP_SESSION_UNAVAILABLE).
     * 여기서는 동의 문서를 넣지 않는다. 문서가 없어도 세션을 먼저 확인해 401이어야 한다("가입 진행 상태 조회" 오류 응답).
     * 웹은 로그인하지 않은 방문자의 401만 비회원으로 본다.
     */
    @Nested
    @DisplayName("쓸 수 있는 가입 세션이 없으면 401 SIGNUP_SESSION_UNAVAILABLE이다")
    class Unavailable {

        @Test
        @DisplayName("가입 쿠키가 없을 때")
        void missingCookie() throws Exception {
            assertUnavailable(http.send(request().build(), HttpResponse.BodyHandlers.ofString()));
        }

        @Test
        @DisplayName("저장된 적 없는 토큰일 때")
        void unknownToken() throws Exception {
            insertSession(null, NOW.plus(Duration.ofMinutes(20)), null);

            assertUnavailable(send(RandomToken.generate().value()));
        }

        @Test
        @DisplayName("만료 시각이 지금과 같을 때 (경계)")
        void expiresNow() throws Exception {
            assertUnavailable(send(insertSession(null, NOW, null)));
        }

        @Test
        @DisplayName("만료 시각이 지났을 때")
        void expired() throws Exception {
            assertUnavailable(send(insertSession(null, NOW.minus(Duration.ofMinutes(1)), null)));
        }

        @Test
        @DisplayName("가입 완료로 소비됐을 때")
        void consumed() throws Exception {
            assertUnavailable(send(insertSession(null, NOW.plus(Duration.ofMinutes(20)), NOW.minus(Duration.ofMinutes(1)))));
        }

        private void assertUnavailable(HttpResponse<String> res) throws Exception {
            JsonNode body = json.readTree(res.body());

            assertThat(res.statusCode()).isEqualTo(401);
            assertThat(body.get("code").asString()).isEqualTo("SIGNUP_SESSION_UNAVAILABLE");
            assertThat(body.get("message").asString()).isNotBlank();
            assertThat(body.get("requestId").asString()).isEqualTo(res.headers().firstValue(RequestIdFilter.HEADER).orElseThrow());
            assertThat(res.headers().firstValue("Cache-Control")).hasValue("private, no-store");
        }
    }

    /** 세션 행을 직접 넣고 쿠키 값을 돌려준다. 공급자가 있으면 소셜 가입 세션이다(provider와 provider_subject는 함께 있어야 한다). */
    private String insertSession(String provider, Instant expiresAt, Instant consumedAt) {
        RandomToken token = RandomToken.generate();
        jdbc.update("""
                INSERT INTO signup_sessions (id, session_token_hash, provider, provider_subject, created_at, expires_at, consumed_at)
                VALUES (uuidv7(), ?, ?, ?, ?, ?, ?)
                """,
                token.hash(), provider, provider == null ? null : "subject-1",
                Timestamp.from(expiresAt.minus(Duration.ofMinutes(30))), Timestamp.from(expiresAt),
                consumedAt == null ? null : Timestamp.from(consumedAt));
        return token.value();
    }

    private void insertRequired() {
        ConsentDocumentFixtures.insertRequired(owner, NOW.minus(Duration.ofDays(1)));
    }

    private void insertConsent(String code, String version, String title, Instant effectiveAt) {
        ConsentDocumentFixtures.insert(owner, code, version, title, effectiveAt);
    }

    private void clear() {
        jdbc.update("DELETE FROM signup_sessions");
        owner.update("DELETE FROM consent_document_versions");
    }

    private HttpResponse<String> send(String token) throws Exception {
        return http.send(request().header("Cookie", "plasurf_signup=" + token).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request() {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH)).header("Accept", "application/json").GET();
    }
}
