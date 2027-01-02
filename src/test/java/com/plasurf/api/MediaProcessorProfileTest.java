package com.plasurf.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.mediaprocessor.ProcessorProbeController;
import com.plasurf.api.support.PostgresTestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 처리기는 DB 접속 정보와 버킷 이름만으로 뜨고 회원 API를 싣지 않는다.
 *
 * 주의: spring.config.location으로 테스트 설정(classpath:/config/)을 읽지 않는다. 읽으면 테스트용 HMAC 키와 메일 설정이 들어가
 * 키 없이 뜨는지 확인할 수 없다.
 * 근거: plasurf-docs infrastructure/deployment.md "실행 환경"
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        args = {"--spring.config.location=optional:classpath:/",
            "--plasurf.storage.uploads-bucket=uploads", "--plasurf.storage.media-bucket=media"})
@ActiveProfiles("mediaprocessor")
@Import(PostgresTestDatabase.class)
@DisplayName("mediaprocessor 프로필")
class MediaProcessorProfileTest {

    /** mediaprocessor 패키지 밖에서 처리기가 싣는 클래스. 처리기에 공통 빈을 더할 때만 여기에 더한다. */
    private static final Set<String> SHARED = Set.of(
            "com.plasurf.api.PlasurfApiApplication",
            "com.plasurf.api.MediaProcessorBeans",
            "com.plasurf.api.config.ClockConfig",
            "com.plasurf.api.common.error.GlobalExceptionHandler",
            "com.plasurf.api.common.web.RequestIdFilter",
            "com.plasurf.api.infra.storage.CloudStorageObjects",
            "com.plasurf.api.infra.metrics.MetricsConfig",
            "com.plasurf.api.infra.metrics.GoogleMetricsSender");

    private final ApplicationContext context;
    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Autowired
    MediaProcessorProfileTest(ApplicationContext context) {
        this.context = context;
    }

    @Test
    @DisplayName("mediaprocessor 패키지와 정해 둔 공통 클래스 말고는 앱의 빈을 만들지 않는다")
    void createsOnlyAllowedBeans() {
        Set<String> outside = Arrays.stream(context.getBeanDefinitionNames())
                .map(context::getType)
                .filter(Objects::nonNull)
                // 중첩 클래스, 람다, 프록시는 바깥 클래스 이름으로 센다.
                .map(type -> type.getName().split("\\$")[0])
                .filter(name -> name.startsWith("com.plasurf.api."))
                .filter(name -> !name.startsWith("com.plasurf.api.mediaprocessor.")
                        && !name.startsWith("com.plasurf.api.support."))
                .collect(Collectors.toSet());

        assertThat(outside).isSubsetOf(SHARED);
        assertThat(context.getBeanNamesForType(Clock.class)).hasSize(1);
        assertThat(context.getBeanNamesForType(ProcessorProbeController.class)).hasSize(1);
    }

    @Test
    @DisplayName("JPA를 쓰지 않고 DB 연결 풀은 최대 2개다")
    void usesSmallPoolWithoutJpa() {
        assertThat(context.getBeanNamesForType(EntityManagerFactory.class)).isEmpty();
        assertThat(context.getBean(DataSource.class))
                .isInstanceOfSatisfying(HikariDataSource.class, pool -> assertThat(pool.getMaximumPoolSize()).isEqualTo(2));
    }

    @Test
    @DisplayName("회원 API 경로(/api/v1) 아래에 매핑한 처리 메서드가 하나도 없다")
    void mapsNoMemberApiPaths() {
        var mapping = context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);

        assertThat(mapping.getHandlerMethods().keySet())
                .flatExtracting(info -> info.getPatternValues())
                .noneMatch(pattern -> pattern.startsWith(ApiPaths.V1));
    }

    @ParameterizedTest
    @DisplayName("회원 API 경로는 공통 오류 형식의 404다")
    @CsvSource({
        "GET, /api/v1/places",
        "GET, /api/v1/consent-documents/termsOfService/2026-01-01",
        "GET, /api/v1/auth/oauth/google/callback",
        "POST, /api/v1/auth/session",
        "POST, /api/v1/auth/session/refresh"
    })
    void hidesMemberApiPaths(String method, String path) throws IOException, InterruptedException {
        HttpResponse<String> response = send(method, path);

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("\"code\":\"NOT_FOUND\"");
        assertThat(response.headers().firstValue("X-Request-Id")).isPresent();
    }

    @Test
    @DisplayName("처리하지 못한 오류의 응답에는 예외 메시지와 스택이 없다")
    void hidesExceptionDetails() throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", ProcessorProbeController.FAILING_PATH);

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body())
                .contains("\"code\":\"INTERNAL_ERROR\"")
                .doesNotContain(ProcessorProbeController.SECRET_IN_EXCEPTION, "IllegalStateException", "trace");
    }

    private HttpResponse<String> send(String method, String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
