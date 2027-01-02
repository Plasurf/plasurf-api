package com.plasurf.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.support.FakeStorageServer;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.OtlpMessage;
import com.plasurf.api.support.PostgresTestDatabase;
import io.micrometer.registry.otlp.OtlpConfig;
import io.micrometer.registry.otlp.OtlpMetricsSender;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * 앱을 지표를 켜고 띄워, 가짜 수신 서버가 받은 것을 확인한다. 설정은 운영과 같은 환경 변수 이름으로 준다.
 * 끌 때의 동작을 보려고 테스트 프레임워크의 컨텍스트를 쓰지 않고 직접 띄우고 닫는다.
 * 근거: plasurf-docs infrastructure/operations.md "앱에서 보내는 지표"
 */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("지표를 켠 앱")
class MetricsExportTest {

    private static final List<String> POOL_METRICS = List.of("hikaricp.connections.acquire", "hikaricp.connections.acquire.max",
            "hikaricp.connections.active", "hikaricp.connections.pending", "hikaricp.connections.timeout");
    private static final List<Double> ACQUIRE_BOUNDS_MILLIS =
            List.of(1.0, 5.0, 10.0, 50.0, 100.0, 500.0, 1000.0, 2000.0, 5000.0, 30000.0);
    private static final String BODY = "secret-response-body";

    private final FakeStorageServer receiver = new FakeStorageServer();
    private final List<byte[]> received = new CopyOnWriteArrayList<>();
    private ConfigurableApplicationContext context;

    @AfterEach
    void stop() {
        if (context != null) {
            context.close();
        }
        receiver.close();
    }

    @ParameterizedTest
    @DisplayName("끌 때 마지막 값을 보내고, 연결 풀 지표와 정한 업무 지표, 리소스 속성만 담는다")
    @CsvSource({"default, plasurf-api", "mediaprocessor, media-processor"})
    void sendsMetricsOnShutdown(String profile, String serviceName) {
        receiver.behave(exchange -> {
            received.add(exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(200, -1);
        });
        // 첫 전송은 간격의 경계(예: 매분 0초)에 맞춰 예약된다. 60초로 두면 경계 근처에서 종료 전송과 섞인다.
        context = start(profile, "--management.otlp.metrics.export.step=1d");
        // Boot의 기본 전송기는 토큰 없이 보낸다.
        assertThat(context.getBean(OtlpMetricsSender.class).getClass().getSimpleName()).isEqualTo("GoogleMetricsSender");
        OtlpConfig config = context.getBean(OtlpConfig.class);
        // 타이머 하나는 값 2개(분포와 .max)라 meter 수로 세는 묶음은 100까지다. Telemetry API는 요청 하나에 값 200개까지 받는다.
        assertThat(config.batchSize()).isEqualTo(100);
        assertThat(received).isEmpty();

        context.close();

        assertThat(received).hasSize(1);
        OtlpMessage message = OtlpMessage.parse(received.getFirst());
        // 값 하나마다 이름과 라벨이 정확히 정해진 조합이다. 처음부터 0으로 있고, 요청 하나의 상한 200개보다 훨씬 적다.
        List<String> business = profile.equals("default") ? memberPoints() : mediaPoints();
        assertThat(message.points()).filteredOn(point -> point.startsWith("hikaricp.")).hasSize(5)
                .allSatisfy(point -> assertThat(point).matches(".*\\{pool=HikariPool-[0-9]+}"));
        assertThat(message.names()).containsAll(POOL_METRICS);
        // Google 분포 형식은 경계가 하나 이상이어야 한다. 가짜 수신 서버는 무엇이든 받으므로 이름과 관계없이 여기서 확인한다.
        assertThat(message.histograms()).allSatisfy(histogram -> {
            assertThat(histogram.explicitBounds()).as(histogram.name()).isNotEmpty();
            assertThat(histogram.bucketCounts()).as(histogram.name()).isEqualTo(histogram.explicitBounds().size() + 1);
        });
        assertThat(message.histograms()).filteredOn(histogram -> histogram.name().equals("hikaricp.connections.acquire"))
                .singleElement()
                .extracting(OtlpMessage.Histogram::explicitBounds)
                .isEqualTo(ACQUIRE_BOUNDS_MILLIS);
        assertThat(message.points()).filteredOn(point -> !point.startsWith("hikaricp."))
                .map(MetricsExportTest::sortedLabels)
                .containsExactlyInAnyOrderElementsOf(business);
        assertThat(message.resource()).containsOnlyKeys("gcp.project_id", "cloud.region", "cloud.platform", "service.name",
                        "service.instance.id", "telemetry.sdk.name", "telemetry.sdk.language", "telemetry.sdk.version")
                .containsAllEntriesOf(Map.of("gcp.project_id", "test-project", "cloud.region", "test-region",
                        "cloud.platform", "gcp_cloud_run", "service.name", serviceName));
        assertThat(UUID.fromString(message.resource().get("service.instance.id"))).isNotNull();
    }

    @Test
    @DisplayName("수신 서버가 500이거나 멈춰도 DB를 쓰는 요청이 되고, 실패는 스택 없이 한 줄이며, 앱이 꺼진다")
    void keepsServingWhenReceiverFails(CapturedOutput output) throws Exception {
        var rejected = new CountDownLatch(2);
        var stalled = new CountDownLatch(1);
        var stall = new boolean[1];
        receiver.behave(exchange -> {
            synchronized (stall) {
                if (!stall[0]) {
                    rejected.countDown();
                    FakeStorageServer.respond(500, BODY.getBytes(StandardCharsets.UTF_8)).handle(exchange);
                    return;
                }
            }
            stalled.countDown();
            receiver.hang().handle(exchange);
        });
        context = start("default", "--management.otlp.metrics.export.step=1s");

        assertThat(rejected.await(10, TimeUnit.SECONDS)).isTrue();
        assertRequestSucceeds();
        synchronized (stall) {
            stall[0] = true;
        }
        assertThat(stalled.await(10, TimeUnit.SECONDS)).isTrue();
        assertRequestSucceeds();

        long started = System.nanoTime();
        context.close();

        // 보내던 전송(2초)을 기다리고 마지막 값을 보낸다(2초).
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(7));
        LogCheck.all(output).hasLine("WARN", "지표를 보내지 못했다", "reason=HTTP_500")
                .hasLine("WARN", "지표를 보내지 못했다", "reason=TIMEOUT")
                .lacks("응답 본문", BODY)
                .lacks("Micrometer의 실패 로그", "Failed to publish metrics")
                .lacks("전송 라이브러리의 실패 로그", "Failed to export");
    }

    private static List<String> memberPoints() {
        List<String> points = new ArrayList<>();
        for (String purpose : List.of("SIGNUP", "PROFILE_DELETE", "WITHDRAWAL_REQUEST", "PASSWORD_RESET")) {
            for (String result : List.of("ACCEPTED", "FAILED", "UNCONFIRMED")) {
                points.add("plasurf.mail.sends{purpose=" + purpose + ", realm=MEMBER, result=" + result + "}");
            }
            points.add("plasurf.mail.rate_limited{purpose=" + purpose + ", realm=MEMBER}");
            for (String limit : List.of("REQUEST_RATE", "DAILY_QUOTA", "MONTHLY_QUOTA")) {
                points.add("plasurf.mail.provider_limit_exceeded{limit_type=" + limit + ", purpose=" + purpose + ", realm=MEMBER}");
            }
        }
        points.add("plasurf.login.blocks{realm=MEMBER, scope=ACCOUNT}");
        points.add("plasurf.login.blocks{realm=MEMBER, scope=SOURCE}");
        points.add("plasurf.oauth.interruptions{stage=START}");
        points.add("plasurf.oauth.interruptions{stage=CALLBACK}");
        return points;
    }

    private static List<String> mediaPoints() {
        return Stream.of("UNSUPPORTED_TYPE", "TOO_LARGE", "PROCESSING_FAILED")
                .map(code -> "plasurf.media.conversion_failures{code=" + code + "}")
                .toList();
    }

    /** 라벨 순서는 정해져 있지 않아 이름순으로 맞춘다. */
    private static String sortedLabels(String point) {
        int open = point.indexOf('{');
        String[] labels = point.substring(open + 1, point.length() - 1).split(", ");
        Arrays.sort(labels);
        return point.substring(0, open) + "{" + String.join(", ", labels) + "}";
    }

    /** 회원 API는 다른 테스트처럼 프로필 없이 띄운다. 그래야 테스트 설정의 키가 쓰인다. */
    private ConfigurableApplicationContext start(String profile, String... extra) {
        List<String> arguments = new ArrayList<>(PostgresTestDatabase.arguments());
        arguments.addAll(List.of("--server.port=0", "--spring.profiles.active=" + profile, "--PLASURF_METRICS_ENABLED=true",
                "--PLASURF_METRICS_PROJECT_ID=test-project", "--PLASURF_METRICS_LOCATION=test-region",
                "--management.otlp.metrics.export.url=" + receiver.baseUrl() + "/v1/metrics",
                "--plasurf.storage.uploads-bucket=uploads", "--plasurf.storage.media-bucket=media"));
        arguments.addAll(Arrays.asList(extra));
        return SpringApplication.run(PlasurfApiApplication.class, arguments.toArray(String[]::new));
    }

    private void assertRequestSucceeds() throws IOException, InterruptedException {
        String port = context.getEnvironment().getProperty("local.server.port");
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/v1/consent-documents/termsOfService/2026-01-01"))
                .timeout(Duration.ofSeconds(3))
                .build();
        // 없는 문서라 DB를 읽고 404다.
        assertThat(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(404);
    }
}
