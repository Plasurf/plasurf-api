package com.plasurf.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.infra.storage.CloudStorageObjects;
import com.plasurf.api.infra.storage.EvidencePhotos;
import com.plasurf.api.mediaprocessor.ProcessorProbeController;
import com.plasurf.api.support.PostgresTestDatabase;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

// application-api.yml은 테스트 설정(classpath:/config/)의 키를 덮어써서, 프로필이 읽는 환경 변수 이름으로 테스트 값을 준다.
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "PLASURF_EMAIL_CODE_HMAC_KEY=test-only-email-code-hmac-key-0000000000",
            "PLASURF_ACCESS_TOKEN_SIGNING_KEY=test-only-access-token-signing-key-000000",
            "PLASURF_LOGIN_THROTTLE_HMAC_KEY=test-only-login-throttle-hmac-key-00000000",
            "PLASURF_PASSWORD_RESET_HMAC_KEY=test-only-password-reset-hmac-key-00000000"
        })
@ActiveProfiles("api")
@Import(PostgresTestDatabase.class)
@DisplayName("api 프로필")
class MemberApiProfileTest {

    private final ApplicationContext context;

    @LocalServerPort
    private int port;

    @Autowired
    MemberApiProfileTest(ApplicationContext context) {
        this.context = context;
    }

    @Test
    @DisplayName("mediaprocessor 패키지의 빈을 만들지 않는다")
    void excludesProcessorBeans() {
        assertThat(context.getBeanNamesForType(ProcessorProbeController.class)).isEmpty();
    }

    /** 근거: plasurf-docs infrastructure/deployment.md "객체 저장소"(api는 evidence에 최초 생성만 한다) */
    @Test
    @DisplayName("임의의 객체를 쓸 수 있는 저장소 클라이언트는 빈으로 싣지 않고, 증빙 복사만 싣는다")
    void exposesEvidenceCopyOnly() {
        assertThat(context.getBeanNamesForType(CloudStorageObjects.class)).isEmpty();
        assertThat(context.getBeanNamesForType(EvidencePhotos.class)).hasSize(1);
    }

    /** MediaProcessorProfileTest가 404를 기대하는 경로가 회원 API에 실제로 있는지 본다. 없는 경로면 그 검사는 늘 통과한다. */
    @Test
    @DisplayName("회원 API 경로를 매핑한다")
    void mapsMemberApiPaths() {
        var mapping = context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);

        assertThat(mapping.getHandlerMethods().keySet())
                .flatExtracting(info -> info.getPatternValues())
                .contains(
                        "/api/v1/places",
                        "/api/v1/consent-documents/{code}/{version}",
                        "/api/v1/auth/oauth/{provider}/callback",
                        "/api/v1/auth/session",
                        "/api/v1/auth/session/refresh");
    }

    @ParameterizedTest
    @DisplayName("처리기 경로는 404다")
    @ValueSource(strings = {"/events/storage", ProcessorProbeController.PATH})
    void hidesProcessorPaths(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(404);
    }
}
