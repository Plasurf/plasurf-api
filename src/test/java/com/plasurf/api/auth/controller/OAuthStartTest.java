package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.infra.oauth.OAuthClient;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.OAuthApiTest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import tools.jackson.databind.JsonNode;

/**
 * 소셜 로그인 시작. 공급자는 가짜다(support/FakeOAuthProviders).
 * 기준: plasurf-docs design/api/authentication.md "소셜 로그인 시작", "콜백 처리 규칙"(returnPath),
 *       design/authentication.md "소셜 로그인과 연동", design/data-model.md member_oauth_requests,
 *       design/api/openapi/member/authentication.yaml startOAuthLogin, infrastructure/deployment.md "쿠키와 요청 출처 검증"
 */
@DisplayName("소셜 로그인 시작 API")
class OAuthStartTest extends OAuthApiTest {

    private static final Instant NOW = FixedTestClock.NOW;

    @Nested
    @DisplayName("시작")
    class Start {

        @Test
        @DisplayName("200 { authorizationUrl }, 캐시 금지, 10분 확인 쿠키. DB에는 해시만 넣고 PKCE와 nonce를 공급자에 맞춰 만든다")
        void storesAttempt() throws Exception {
            HttpResponse<String> res = start("kakao", "{\"returnPath\":\"/places/1\"}");

            assertThat(res.statusCode()).isEqualTo(200);
            JsonNode body = json.readTree(res.body());
            assertThat(body.propertyNames()).containsExactly("authorizationUrl");
            assertThat(body.get("authorizationUrl").asString()).startsWith("https://provider.test/authorize?state=");
            assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
            assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
            assertThat(cookies(res)).containsOnlyKeys(OAUTH);
            assertThat(cookies(res).get(OAUTH).attributes())
                    .containsExactlyInAnyOrder("Path=/api/v1", "Max-Age=600", "Secure", "HttpOnly", "SameSite=Lax");
            Map<String, Object> row = jdbc.queryForMap("SELECT * FROM member_oauth_requests");
            OAuthClient.AuthorizationParameters sent = kakao.started;
            assertThat(row).containsEntry("provider", "kakao").containsEntry("purpose", "SIGN_IN")
                    .containsEntry("member_session_id", null).containsEntry("return_path", "/places/1");
            assertThat((byte[]) row.get("state_hash")).isEqualTo(RandomToken.hashOf(sent.state()));
            assertThat((byte[]) row.get("browser_binding_hash")).isEqualTo(RandomToken.hashOf(cookies(res).get(OAUTH).value()));
            assertThat((byte[]) row.get("oidc_nonce_hash")).isEqualTo(RandomToken.hashOf(sent.nonce()));
            assertThat(sent.codeChallenge()).isEqualTo(Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(RandomToken.hashOf((String) row.get("pkce_verifier"))));
            assertThat(sent.redirectUri()).isEqualTo("https://api.plasurf.com/api/v1/auth/oauth/kakao/callback");
            assertThat(((Timestamp) row.get("created_at")).toInstant()).isEqualTo(NOW);
            assertThat(((Timestamp) row.get("expires_at")).toInstant()).isEqualTo(NOW.plus(Duration.ofMinutes(10)));
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"", "{}", "{\"other\":1}"})
        @DisplayName("본문은 없어도 된다. 쓰지 않는 PKCE와 nonce 칸은 NULL이다")
        void bodyIsOptional(String body) throws Exception {
            assertThat(start("google", body).statusCode()).isEqualTo(200);

            assertThat(jdbc.queryForMap("SELECT return_path, pkce_verifier, oidc_nonce_hash FROM member_oauth_requests").values())
                    .containsOnlyNulls();
            assertThat(google.started.codeChallenge()).isNull();
            assertThat(google.started.nonce()).isNull();
        }

        @ParameterizedTest
        @ValueSource(strings = {"[]", "null", "\"/a\"", "{", "{\"returnPath\":1}", "{\"returnPath\":null}", "{\"returnPath\":[\"/a\"]}"})
        @DisplayName("객체가 아니거나 returnPath가 문자열이 아니면 출처를 보기 전에 400(허용하지 않는 Origin은 CORS가 먼저 403이라 Origin 없이 본다)")
        void rejectsMalformedBody(String body) throws Exception {
            assertStartError(post("kakao", body, "application/json", null), 400, "VALIDATION_FAILED");
        }

        @Test
        @DisplayName("JSON이 아닌 Content-Type은 415")
        void rejectsOtherContentType() throws Exception {
            assertStartError(post("kakao", "returnPath=/a", "application/x-www-form-urlencoded", ORIGIN), 415, "UNSUPPORTED_MEDIA_TYPE");
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"http://evil.test", "http://web.test/"})
        @DisplayName("Origin이 없거나 허용 출처가 아니면 returnPath를 보기 전에 403")
        void verifiesOrigin(String origin) throws Exception {
            assertStartError(post("kakao", "{\"returnPath\":\"//evil\"}", "application/json", origin), 403, "FORBIDDEN");
        }

        static Stream<String> allowedPaths() {
            return Stream.of("/", "/places/1?tab=review&sort=new#top", "/검색/서핑 스팟", "/a//b", "/" + "a".repeat(2045),
                    "/" + "가".repeat(227), "/" + "\uD83C\uDFC4".repeat(170));
        }

        @ParameterizedTest
        @MethodSource("allowedPaths")
        @DisplayName("내부 경로는 그대로 저장한다")
        void storesInternalPath(String path) throws Exception {
            assertThat(start("kakao", json.writeValueAsString(Map.of("returnPath", path))).statusCode()).isEqualTo(200);

            assertThat(jdbc.queryForObject("SELECT return_path FROM member_oauth_requests", String.class)).isEqualTo(path);
        }

        static Stream<String> rejectedPaths() {
            return Stream.of("", "places", "//evil.test", "/\\evil.test", "http://evil.test", "/a\nb", "/a\u0000", "/a\u007f",
                    "/a\u0085", "/" + "a".repeat(2046), "/" + "가".repeat(228), "/" + "\uD83C\uDFC4".repeat(171));
        }

        @ParameterizedTest
        @MethodSource("rejectedPaths")
        @DisplayName("내부 경로가 아니면 공급자 설정을 보기 전에 400")
        void rejectsOtherPath(String path) throws Exception {
            String body = json.writeValueAsString(Map.of("returnPath", path));

            assertStartError(post("naver", body, "application/json", ORIGIN), 400, "VALIDATION_FAILED");
        }

        @Test
        @DisplayName("짝 없는 서로게이트가 든 경로는 저장할 수 없어 400")
        void rejectsLoneSurrogate() throws Exception {
            assertStartError(start("kakao", "{\"returnPath\":\"/a\\ud800\"}"), 400, "VALIDATION_FAILED");
        }

        @Test
        @DisplayName("설정되지 않은 공급자는 503 OAUTH_START_UNAVAILABLE")
        void unconfiguredProvider() throws Exception {
            assertStartError(start("naver", null), 503, "OAUTH_START_UNAVAILABLE");
        }

        @ParameterizedTest
        @ValueSource(strings = {"twitter", "KAKAO"})
        @DisplayName("모르는 provider는 본문과 출처보다 먼저 400이다")
        void unknownProvider(String provider) throws Exception {
            assertStartError(post(provider, "[]", "application/json", null), 400, "VALIDATION_FAILED");
        }

        @Test
        @DisplayName("저장이 실패하면 503이고 ERROR 로그를 남긴다")
        void insertFails(CapturedOutput output) throws Exception {
            double before = interruptions("START");
            LogCheck log = LogCheck.fromNow(output);
            withoutPrivilege("INSERT", "member_oauth_requests",
                    () -> assertStartError(start("kakao", null), 503, "OAUTH_START_UNAVAILABLE"));

            log.hasLine("ERROR", "DB 오류로 OAuth 요청을 중단했다", "stage=start");
            assertThat(interruptions("START")).isEqualTo(before + 1);
        }

        @Test
        @DisplayName("DB 연결을 얻지 못하면 503이고 아무것도 저장하지 않는다")
        void noConnection(CapturedOutput output) throws Exception {
            double before = interruptions("START");
            LogCheck log = LogCheck.fromNow(output);

            withPool(dataSource.getMaximumPoolSize(),
                    () -> assertStartError(start("kakao", null), 503, "OAUTH_START_UNAVAILABLE"));

            log.hasLine("ERROR", "DB 오류로 OAuth 요청을 중단했다", "stage=start");
            assertThat(count("member_oauth_requests")).isZero();
            assertThat(interruptions("START")).isEqualTo(before + 1);
        }
    }
}
