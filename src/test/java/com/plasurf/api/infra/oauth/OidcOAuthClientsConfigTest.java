package com.plasurf.api.infra.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.support.LogCheck;
import java.time.Clock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/** 기준: plasurf-docs design/api/authentication.md "소셜 로그인 시작"(앱 키가 없으면 503) */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("앱 키에 따른 공급자 등록")
class OidcOAuthClientsConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(Clock.class, Clock::systemUTC)
            .withUserConfiguration(OidcOAuthClientsConfig.class);

    @Test
    @DisplayName("키가 없거나 빈 문자열이면 공급자를 만들지 않고 앱은 뜬다")
    void skipsWithoutKeys(CapturedOutput output) {
        runner.withPropertyValues("plasurf.oauth.google.client-id=", "plasurf.oauth.google.client-secret= ",
                        "plasurf.oauth.kakao.client-id=", "plasurf.oauth.kakao.client-secret=")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(OAuthClient.class));

        LogCheck.all(output).hasLines(0, "OAuth 앱 키가 하나만");
    }

    @Test
    @DisplayName("키가 둘 다 있는 공급자만 만든다")
    void registersConfiguredProviders() {
        runner.withPropertyValues("plasurf.oauth.google.client-id=id-g", "plasurf.oauth.google.client-secret=secret-g",
                        "plasurf.oauth.kakao.client-id=", "plasurf.oauth.kakao.client-secret=")
                .run(context -> assertThat(context.getBeansOfType(OAuthClient.class).values())
                        .extracting(OAuthClient::provider).containsExactly(OAuthProvider.GOOGLE));
        runner.withPropertyValues("plasurf.oauth.google.client-id=id-g", "plasurf.oauth.google.client-secret=secret-g",
                        "plasurf.oauth.kakao.client-id=id-k", "plasurf.oauth.kakao.client-secret=secret-k")
                .run(context -> assertThat(context.getBeansOfType(OAuthClient.class).values())
                        .extracting(OAuthClient::provider)
                        .containsExactlyInAnyOrder(OAuthProvider.GOOGLE, OAuthProvider.KAKAO));
    }

    @Test
    @DisplayName("키가 하나만 있으면 만들지 않고 빠진 설정 이름을 WARN으로 남긴다. 값은 남기지 않는다")
    void warnsOnHalfConfiguration(CapturedOutput output) {
        runner.withPropertyValues("plasurf.oauth.google.client-id=id-only-41", "plasurf.oauth.google.client-secret=",
                        "plasurf.oauth.kakao.client-id=", "plasurf.oauth.kakao.client-secret=secret-only-92")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(OAuthClient.class));

        LogCheck.all(output).hasLine("WARN", "plasurf.oauth.google.client-secret")
                .hasLine("WARN", "plasurf.oauth.kakao.client-id")
                .lacks("클라이언트 ID", "id-only-41").lacks("클라이언트 비밀", "secret-only-92");
    }

    @Test
    @DisplayName("application-api.yml은 환경 변수가 없으면 앱 키가 비어 있다")
    void apiProfileDefaults() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources()
                .addFirst(new YamlPropertySourceLoader().load("api", new ClassPathResource("application-api.yml")).getFirst());

        for (String name : new String[] {"google.client-id", "google.client-secret", "kakao.client-id", "kakao.client-secret"}) {
            assertThat(env.getProperty("plasurf.oauth." + name)).as(name).isEmpty();
        }
    }
}
