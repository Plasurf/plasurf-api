package com.plasurf.api.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/** 설정 상태별 동작. 근거: 이슈 #134, plasurf-docs design/api/README.md "이미지 업로드 공통 규약" */
@DisplayName("설정에 따른 회원 이미지 주소")
class MemberImageUrlsConfigTest {

    private static final String ID = "test-only-access-id";
    private static final String SECRET = "test-only-hmac-secret-000000000000";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(Clock.class, () -> Clock.fixed(Instant.parse("2026-12-26T20:30:45.900Z"), ZoneOffset.UTC))
            .withUserConfiguration(MemberImageUrlsConfig.class, PlacePhotoUrlsConfig.class);

    @Test
    @DisplayName("키와 두 버킷이 있으면 초로 자른 시각에서 10분짜리 업로드 주소와 미리보기 주소를 만든다")
    void signs() {
        with("test-media", "test-uploads", ID, SECRET).run(context -> {
            MemberImageUrls urls = context.getBean(MemberImageUrls.class);
            Clock clock = context.getBean(Clock.class);

            MemberImageUrls.SignedUpload upload = urls.upload("members/a", "image/png", clock.instant()).orElseThrow();

            assertThat(upload.expiresAt()).isEqualTo(Instant.parse("2026-12-26T20:40:45Z"));
            assertThat(upload.url()).startsWith("https://storage.googleapis.com/test-uploads/members/a?")
                    .contains("&X-Goog-Date=20261226T203045Z&X-Goog-Expires=600&");
            assertThat(upload.headers()).isEqualTo(Map.of("Content-Type", "image/png", "x-goog-content-length-range", "1,20971520"));
            assertThat(urls.download("members/a.webp").orElseThrow())
                    .startsWith("https://storage.googleapis.com/test-media/members/a.webp?").contains("&X-Goog-Expires=300&");
        });
    }

    @Test
    @DisplayName("키가 없으면 버킷이 있든 없든 시작하고 주소를 만들지 않는다")
    void disabled() {
        for (String bucket : new String[] {"test-uploads", "", "gs://x"}) {
            with("test-media", bucket, "", " ").run(context -> {
                MemberImageUrls urls = context.getBean(MemberImageUrls.class);
                assertThat(urls.upload("members/a", "image/png", Instant.now())).isEmpty();
                assertThat(urls.download("members/a.webp")).isEmpty();
            });
        }
    }

    @Test
    @DisplayName("키가 있는데 버킷이 없거나 이름에 /나 :가 있으면 시작하지 않는다. 메시지에는 설정 이름만 적는다")
    void rejects() {
        rejects(with("test-media", " ", ID, SECRET), "plasurf.storage.uploads-bucket");
        rejects(with("test-media", "gs://test-uploads", ID, SECRET), "plasurf.storage.uploads-bucket");
        rejects(with("test-media", "test-uploads/x", ID, SECRET), "plasurf.storage.uploads-bucket");
        rejects(with("test-media", "test:uploads", ID, SECRET), "plasurf.storage.uploads-bucket");
        rejects(with("", "test-uploads", ID, SECRET), "plasurf.storage.media-bucket");
    }

    @Test
    @DisplayName("application-api.yml은 uploads 버킷 환경 변수를 읽고, 없으면 빈 값이다")
    void apiProfileProperties() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources()
                .addFirst(new YamlPropertySourceLoader().load("api", new ClassPathResource("application-api.yml")).getFirst());
        assertThat(env.getProperty("plasurf.storage.uploads-bucket")).isEmpty();

        env.getPropertySources().addFirst(new MapPropertySource("vars", Map.of("PLASURF_STORAGE_UPLOADS_BUCKET", "u")));

        assertThat(env.getProperty("plasurf.storage.uploads-bucket")).isEqualTo("u");
    }

    private ApplicationContextRunner with(String media, String uploads, String accessId, String secret) {
        return runner.withPropertyValues("plasurf.storage.media-bucket=" + media, "plasurf.storage.uploads-bucket=" + uploads,
                "plasurf.storage.hmac-access-id=" + accessId, "plasurf.storage.hmac-secret=" + secret);
    }

    private static void rejects(ApplicationContextRunner runner, String settingName) {
        runner.run(context -> {
            assertThat(context).hasFailed();
            StringWriter trace = new StringWriter();
            context.getStartupFailure().printStackTrace(new PrintWriter(trace));
            assertThat(trace.toString()).contains(settingName).doesNotContain(ID, SECRET, "test-uploads");
        });
    }
}
