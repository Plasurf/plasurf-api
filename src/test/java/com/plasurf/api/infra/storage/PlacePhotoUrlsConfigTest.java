package com.plasurf.api.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.support.LogCheck;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Clock;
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

/** 설정 상태별 동작. 근거: 이슈 #131, plasurf-docs design/data-lifecycle.md "공용 장소 사진" */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("설정에 따른 공용 장소 사진 주소")
class PlacePhotoUrlsConfigTest {

    private static final String ID = "test-only-access-id";
    private static final String SECRET = "test-only-hmac-secret-000000000000";
    private static final String BASE = "https://cdn.example.test/";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(Clock.class, Clock::systemUTC)
            .withUserConfiguration(PlacePhotoUrlsConfig.class);

    @Test
    @DisplayName("버킷, 키 ID, 비밀값이 모두 있으면 서명 주소를 만든다. 키 ID와 비밀값은 로그에 남지 않는다")
    void signs(CapturedOutput output) {
        with("test-media", ID, SECRET, "  ").run(context -> assertThat(context.getBean(PlacePhotoUrls.class)
                .urlOf("places/p1.webp").orElseThrow())
                .startsWith("https://storage.googleapis.com/test-media/places/p1.webp?X-Goog-Algorithm=GOOG4-HMAC-SHA256&"));

        LogCheck.all(output).lacks("HMAC 비밀값", SECRET).lacks("HMAC 키 ID", ID);
    }

    @Test
    @DisplayName("키가 없으면 버킷이 있든 없든 기준 주소를 쓰고, 기준 주소도 없으면 주소를 만들지 않고 시작할 때 경고한다")
    void fallsBackToBaseUrl(CapturedOutput output) {
        for (String bucket : new String[] {"test-media", "", "  "}) {
            with(bucket, "", " ", BASE).run(context -> assertThat(context.getBean(PlacePhotoUrls.class).urlOf("places/p1.webp"))
                    .contains(BASE + "places/p1.webp"));
            with(bucket, "", "", "").run(context -> assertThat(context.getBean(PlacePhotoUrls.class).urlOf("places/p1.webp")).isEmpty());
        }

        LogCheck.all(output).hasLines(3, "WARN", "plasurf.place-photo-base-url");
    }

    @Test
    @DisplayName("키 ID와 비밀값 중 하나만 있거나, 키는 있는데 버킷이 없으면 시작하지 않는다")
    void rejectsPartialSettings() {
        rejects(with("test-media", ID, "", ""), "plasurf.storage.hmac-secret");
        rejects(with("", ID, " ", BASE), "plasurf.storage.hmac-secret");
        rejects(with("test-media", "", SECRET, ""), "plasurf.storage.hmac-access-id");
        rejects(with("", "", SECRET, ""), "plasurf.storage.hmac-access-id");
        rejects(with(" ", ID, SECRET, ""), "plasurf.storage.media-bucket");
    }

    @Test
    @DisplayName("버킷에 이름이 아니라 주소나 경로를 넣으면 시작하지 않는다")
    void rejectsBucketAddress() {
        rejects(with("gs://test-media", ID, SECRET, ""), "plasurf.storage.media-bucket");
        rejects(with("test-media/places", ID, SECRET, ""), "plasurf.storage.media-bucket");
    }

    @Test
    @DisplayName("서명 설정과 기준 주소가 함께 있으면 시작하지 않는다")
    void rejectsBothWays() {
        rejects(with("test-media", ID, SECRET, BASE), "plasurf.place-photo-base-url");
    }

    @Test
    @DisplayName("application-api.yml은 세 환경 변수를 읽고, 없으면 빈 값이다")
    void apiProfileProperties() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources()
                .addFirst(new YamlPropertySourceLoader().load("api", new ClassPathResource("application-api.yml")).getFirst());
        for (String name : new String[] {"media-bucket", "hmac-access-id", "hmac-secret"}) {
            assertThat(env.getProperty("plasurf.storage." + name)).as(name).isEmpty();
        }

        env.getPropertySources().addFirst(new MapPropertySource("vars", Map.of("PLASURF_STORAGE_MEDIA_BUCKET", "m",
                "PLASURF_STORAGE_HMAC_ACCESS_ID", "i", "PLASURF_STORAGE_HMAC_SECRET", "s")));

        assertThat(env.getProperty("plasurf.storage.media-bucket")).isEqualTo("m");
        assertThat(env.getProperty("plasurf.storage.hmac-access-id")).isEqualTo("i");
        assertThat(env.getProperty("plasurf.storage.hmac-secret")).isEqualTo("s");
    }

    private ApplicationContextRunner with(String bucket, String accessId, String secret, String baseUrl) {
        return runner.withPropertyValues("plasurf.storage.media-bucket=" + bucket, "plasurf.storage.hmac-access-id=" + accessId,
                "plasurf.storage.hmac-secret=" + secret, "plasurf.place-photo-base-url=" + baseUrl);
    }

    private static void rejects(ApplicationContextRunner runner, String settingName) {
        runner.run(context -> {
            assertThat(context).hasFailed();
            StringWriter trace = new StringWriter();
            context.getStartupFailure().printStackTrace(new PrintWriter(trace));
            assertThat(trace.toString()).contains(settingName).doesNotContain(ID, SECRET);
        });
    }
}
