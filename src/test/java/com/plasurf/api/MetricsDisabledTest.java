package com.plasurf.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.support.PostgresTestDatabase;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.registry.otlp.OtlpMeterRegistry;
import io.micrometer.registry.otlp.OtlpMetricsSender;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

/** 지표 설정이 없으면 지금과 같이 뜬다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresTestDatabase.class)
@DisplayName("지표 설정이 없을 때")
class MetricsDisabledTest {

    @Autowired
    private ApplicationContext context;

    @LocalServerPort
    private int port;

    @Test
    @DisplayName("기본 간격은 60초이고, 보낼 주소는 전송기가 토큰을 보내는 Telemetry API다")
    void defaultsToTelemetryApi() {
        assertThat(context.getEnvironment().getProperty("management.otlp.metrics.export.url"))
                .isEqualTo("https://telemetry.googleapis.com/v1/metrics");
        assertThat(context.getEnvironment().getProperty("management.otlp.metrics.export.step")).isEqualTo("60s");
    }

    @Test
    @DisplayName("지표를 보내는 빈이 없고 actuator 주소가 열리지 않는다")
    void sendsNothing() throws IOException, InterruptedException {
        assertThat(context.getBeanNamesForType(OtlpMeterRegistry.class)).isEmpty();
        assertThat(context.getBeanNamesForType(OtlpMetricsSender.class)).isEmpty();
        // 연결 풀과 업무 지표 밖의 것(JVM, HTTP 등)은 세지도 않는다.
        assertThat(context.getBean(MeterRegistry.class).getMeters())
                .extracting(meter -> meter.getId().getName())
                .containsOnly("plasurf.mail.sends", "plasurf.mail.rate_limited", "plasurf.mail.provider_limit_exceeded",
                        "plasurf.login.blocks", "plasurf.oauth.interruptions",
                        "hikaricp.connections.active", "hikaricp.connections.pending",
                        "hikaricp.connections.acquire", "hikaricp.connections.timeout",
                        // 구간을 정한 타이머는 메모리 레지스트리(SimpleMeterRegistry)가 구간마다 이 이름을 더한다. 켠 앱이 보내는 이름은 늘지 않는다(MetricsExportTest).
                        "hikaricp.connections.acquire.histogram");
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health")).build();
        assertThat(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(404);
    }
}
