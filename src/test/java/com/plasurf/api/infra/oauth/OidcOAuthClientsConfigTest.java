package com.plasurf.api.infra.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.support.LogCheck;
import java.io.IOException;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/** 기준: plasurf-docs design/api/authentication.md "소셜 로그인 시작"(앱 키가 없으면 503) */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("앱 키에 따른 공급자 등록")
class OidcOAuthClientsConfigTest {

    private static final List<String> PROVIDERS = List.of("google", "kakao", "naver");
    private static final List<String> KEYS = List.of("client-id", "client-secret");

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(Clock.class, Clock::systemUTC)
            .withUserConfiguration(OidcOAuthClientsConfig.class);

    @Test
    @DisplayName("키가 없거나 빈 문자열이면 공급자를 만들지 않고 앱은 뜬다")
    void skipsWithoutKeys(CapturedOutput output) {
        runner.withPropertyValues("plasurf.oauth.google.client-id=", "plasurf.oauth.google.client-secret= ",
                        "plasurf.oauth.kakao.client-id=", "plasurf.oauth.kakao.client-secret=",
                        "plasurf.oauth.naver.client-id=", "plasurf.oauth.naver.client-secret=")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(OAuthClient.class));

        LogCheck.all(output).hasLines(0, "OAuth 앱 키가 하나만");
    }

    @Test
    @DisplayName("키가 둘 다 있는 공급자만 만든다")
    void registersConfiguredProviders() {
        runner.withPropertyValues("plasurf.oauth.google.client-id=id-g", "plasurf.oauth.google.client-secret=secret-g",
                        "plasurf.oauth.kakao.client-id=", "plasurf.oauth.kakao.client-secret=",
                        "plasurf.oauth.naver.client-id=", "plasurf.oauth.naver.client-secret=")
                .run(context -> assertThat(context.getBeansOfType(OAuthClient.class).values())
                        .extracting(OAuthClient::provider).containsExactly(OAuthProvider.GOOGLE));
        runner.withPropertyValues("plasurf.oauth.google.client-id=id-g", "plasurf.oauth.google.client-secret=secret-g",
                        "plasurf.oauth.kakao.client-id=id-k", "plasurf.oauth.kakao.client-secret=secret-k",
                        "plasurf.oauth.naver.client-id=id-n", "plasurf.oauth.naver.client-secret=secret-n")
                .run(context -> assertThat(context.getBeansOfType(OAuthClient.class).values())
                        .extracting(OAuthClient::provider)
                        .containsExactlyInAnyOrder(OAuthProvider.GOOGLE, OAuthProvider.KAKAO, OAuthProvider.NAVER));
    }

    @Test
    @DisplayName("키가 하나만 있으면 만들지 않고 빠진 설정 이름을 WARN으로 남긴다. 값은 남기지 않는다")
    void warnsOnHalfConfiguration(CapturedOutput output) {
        runner.withPropertyValues("plasurf.oauth.google.client-id=id-only-41", "plasurf.oauth.google.client-secret=",
                        "plasurf.oauth.kakao.client-id=", "plasurf.oauth.kakao.client-secret=secret-only-92",
                        "plasurf.oauth.naver.client-id=id-only-57", "plasurf.oauth.naver.client-secret=")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(OAuthClient.class));

        LogCheck.all(output).hasLine("WARN", "plasurf.oauth.google.client-secret")
                .hasLine("WARN", "plasurf.oauth.kakao.client-id")
                .hasLine("WARN", "plasurf.oauth.naver.client-secret")
                .lacks("클라이언트 ID", "id-only-41").lacks("네이버 클라이언트 ID", "id-only-57").lacks("클라이언트 비밀", "secret-only-92");
    }

    @Test
    @DisplayName("application-api.yml은 환경 변수가 없으면 앱 키가 비어 있다")
    void apiProfileDefaults() throws Exception {
        StandardEnvironment env = apiEnvironment();

        for (String provider : PROVIDERS) {
            for (String key : KEYS) {
                assertThat(env.getProperty("plasurf.oauth." + provider + "." + key)).as(provider + "." + key).isEmpty();
            }
        }
    }

    @Test
    @DisplayName("application-api.yml은 공급자의 앱 키를 이름이 같은 환경 변수에서 읽는다")
    void apiProfileReadsVariables() throws Exception {
        StandardEnvironment env = apiEnvironment();
        Map<String, Object> variables = new HashMap<>();
        for (String provider : PROVIDERS) {
            for (String key : KEYS) {
                variables.put(variableName(provider, key), "value of " + variableName(provider, key));
            }
        }
        env.getPropertySources().addFirst(new MapPropertySource("variables", variables));

        for (String provider : PROVIDERS) {
            for (String key : KEYS) {
                assertThat(env.getProperty("plasurf.oauth." + provider + "." + key)).as(provider + "." + key)
                        .isEqualTo("value of " + variableName(provider, key));
            }
        }
    }

    private static String variableName(String provider, String key) {
        return ("PLASURF_OAUTH_" + provider + "_" + key.replace('-', '_')).toUpperCase(Locale.ROOT);
    }

    /** 실행하는 셸의 환경 변수를 뺀 application-api.yml만의 환경 */
    private static StandardEnvironment apiEnvironment() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources()
                .addFirst(new YamlPropertySourceLoader().load("api", new ClassPathResource("application-api.yml")).getFirst());
        return env;
    }
}
