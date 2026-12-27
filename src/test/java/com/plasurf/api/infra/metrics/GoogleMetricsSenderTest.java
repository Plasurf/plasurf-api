package com.plasurf.api.infra.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.plasurf.api.infra.storage.StorageAccessToken;
import com.plasurf.api.support.FakeStorageServer;
import com.plasurf.api.support.LogCheck;
import io.micrometer.registry.otlp.OtlpMetricsSender;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * 지표 전송기. 근거: plasurf-docs infrastructure/operations.md "수집 방식", "로그",
 * https://docs.cloud.google.com/stackdriver/docs/reference/telemetry/v1.metrics.post (주소, 범위)
 */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("지표 전송기")
class GoogleMetricsSenderTest {

    private static final String TOKEN = "secret-access-token";
    private static final String BODY = "secret-response-body";
    private static final String WARNING = "지표를 보내지 못했다";
    private static final byte[] METRICS = {10, 1, 2, 3};

    private final FakeStorageServer server = new FakeStorageServer();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @AfterEach
    void stopServer() {
        server.close();
    }

    @Test
    @DisplayName("받은 본문을 그대로 보내고, 기본 주소가 아니면 토큰을 받지도 보내지도 않는다")
    void sendsWithoutTokenToOtherAddress(CapturedOutput output) throws Exception {
        List<String> received = new CopyOnWriteArrayList<>();
        server.behave(exchange -> {
            received.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
                    + exchange.getRequestHeaders().getFirst("Content-Type") + " "
                    + exchange.getRequestHeaders().containsKey("Authorization") + " "
                    + Arrays.toString(exchange.getRequestBody().readAllBytes()));
            exchange.sendResponseHeaders(200, -1);
        });
        List<String> tokens = new CopyOnWriteArrayList<>();
        var sender = new GoogleMetricsSender(http, () -> {
            tokens.add(TOKEN);
            return TOKEN;
        });

        sender.send(request(server.baseUrl() + "/v1/metrics"));

        assertThat(received).containsExactly("POST /v1/metrics application/x-protobuf false [10, 1, 2, 3]");
        assertThat(tokens).isEmpty();
        LogCheck.all(output).hasLines(0, WARNING);
    }

    @Test
    @DisplayName("기본 주소에는 요청마다 토큰을 새로 받아 싣는다")
    void sendsTokenToDefaultAddress() throws Exception {
        List<HttpRequest> sent = new CopyOnWriteArrayList<>();
        List<String> tokens = new CopyOnWriteArrayList<>(List.of("token-1", "token-2"));
        var sender = new GoogleMetricsSender(respondingClient(sent, 200), () -> tokens.removeFirst());

        sender.send(request("https://telemetry.googleapis.com/v1/metrics"));
        sender.send(request("https://telemetry.googleapis.com/v1/metrics"));

        assertThat(sent).extracting(request -> request.headers().allValues("Authorization").toString())
                .containsExactly("[Bearer token-1]", "[Bearer token-2]");
    }

    @Test
    @DisplayName("401과 500은 예외 없이 상태 코드만 한 줄 남기고, 다시 보내지 않는다")
    void logsStatusOnly(CapturedOutput output) throws Exception {
        for (int status : new int[] {401, 500}) {
            List<String> received = new CopyOnWriteArrayList<>();
            server.behave(exchange -> {
                received.add("request");
                FakeStorageServer.respond(status, BODY.getBytes(StandardCharsets.UTF_8)).handle(exchange);
            });
            LogCheck log = LogCheck.fromNow(output);

            new GoogleMetricsSender(http, () -> TOKEN).send(request(server.baseUrl()));

            assertThat(received).hasSize(1);
            log.hasLines(1, WARNING).hasLines(1, "WARN", "reason=HTTP_" + status).lacks("응답 본문", BODY);
        }
    }

    @Test
    @DisplayName("연결을 거부하면 예외 종류만 한 줄 남긴다")
    void logsRefusedConnection(CapturedOutput output) throws Exception {
        String address = server.baseUrl();
        server.close();

        new GoogleMetricsSender(http, () -> TOKEN).send(request(address));

        LogCheck.all(output).hasLines(1, WARNING, "reason=ConnectException").lacks("스택", "java.net.ConnectException");
    }

    @Test
    @DisplayName("응답이 없으면 2초에 끊는다")
    void stopsWaitingForResponse(CapturedOutput output) throws Exception {
        server.behave(server.hang());

        assertEndsAtTimeout(new GoogleMetricsSender(http, () -> TOKEN), server.baseUrl());

        LogCheck.all(output).hasLines(1, WARNING, "reason=TIMEOUT");
    }

    @Test
    @DisplayName("응답 본문이 멈춰도 2초에 끊는다")
    void stopsWaitingForBody(CapturedOutput output) throws Exception {
        server.behave(server.hangInBody(BODY.getBytes(StandardCharsets.UTF_8)));

        assertEndsAtTimeout(new GoogleMetricsSender(http, () -> TOKEN), server.baseUrl());

        LogCheck.all(output).hasLines(1, WARNING, "reason=TIMEOUT");
    }

    @Test
    @DisplayName("200이어도 일부 값을 거절했다는 본문이 있으면 내용 없이 한 줄 남긴다")
    void logsPartialSuccess(CapturedOutput output) throws Exception {
        // ExportMetricsServiceResponse{partial_success{rejected_data_points=1, error_message=BODY}}
        byte[] message = BODY.getBytes(StandardCharsets.UTF_8);
        var partial = new ByteArrayOutputStream();
        partial.writeBytes(new byte[] {10, (byte) (message.length + 4), 8, 1, 18, (byte) message.length});
        partial.writeBytes(message);
        server.behave(FakeStorageServer.respond(200, partial.toByteArray()));

        new GoogleMetricsSender(http, () -> TOKEN).send(request(server.baseUrl()));

        LogCheck.all(output).hasLines(1, WARNING).hasLines(1, "WARN", "reason=PARTIALLY_REJECTED").lacks("응답 본문", BODY);
    }

    @Test
    @DisplayName("거절한 값이 없는 200 본문은 경고하지 않는다")
    void acceptsEmptyPartialSuccess(CapturedOutput output) throws Exception {
        for (byte[] body : List.of(new byte[0], new byte[] {10, 0})) {
            server.behave(FakeStorageServer.respond(200, body));

            new GoogleMetricsSender(http, () -> TOKEN).send(request(server.baseUrl()));
        }

        LogCheck.all(output).hasLines(0, WARNING);
    }

    @Test
    @DisplayName("토큰 발급이 멈춰도 2초에 끝나고, 늦게 받은 토큰으로 보내지 않는다")
    void stopsWaitingForToken(CapturedOutput output) throws Exception {
        List<HttpRequest> sent = new CopyOnWriteArrayList<>();
        var release = new CountDownLatch(1);
        var issued = new CountDownLatch(1);
        StorageAccessToken stuck = () -> {
            // 라이브러리처럼 인터럽트에 끊기지 않고, 받은 인터럽트 표시는 남긴다.
            boolean interrupted = false;
            while (release.getCount() > 0) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            issued.countDown();
            return TOKEN;
        };

        assertEndsAtTimeout(new GoogleMetricsSender(respondingClient(sent, 200), stuck), GoogleMetricsSender.DEFAULT_URL);
        release.countDown();

        assertThat(issued.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200);
        assertThat(sent).isEmpty();
        LogCheck.all(output).hasLines(1, WARNING, "reason=TIMEOUT").lacks("토큰", TOKEN);
    }

    @Test
    @DisplayName("토큰을 받지 못하면 보내지 않고 예외 종류만 남긴다")
    void logsTokenFailure(CapturedOutput output) throws Exception {
        List<HttpRequest> sent = new CopyOnWriteArrayList<>();
        var sender = new GoogleMetricsSender(respondingClient(sent, 200), () -> {
            throw new IOException("token response " + BODY);
        });

        sender.send(request(GoogleMetricsSender.DEFAULT_URL));

        assertThat(sent).isEmpty();
        LogCheck.all(output).hasLines(1, WARNING, "reason=TOKEN_IOException").lacks("예외 메시지", BODY);
    }

    @Test
    @DisplayName("전송 예외의 메시지에 토큰이 있어도 로그에 남기지 않는다")
    void hidesExceptionMessage(CapturedOutput output) throws Exception {
        HttpClient broken = mock(HttpClient.class);
        when(broken.send(any(), any())).thenThrow(new IllegalArgumentException("invalid header Bearer " + TOKEN));

        new GoogleMetricsSender(broken, () -> TOKEN).send(request(GoogleMetricsSender.DEFAULT_URL));

        LogCheck.all(output).hasLines(1, WARNING, "reason=IllegalArgumentException").lacks("토큰", TOKEN);
    }

    private static void assertEndsAtTimeout(GoogleMetricsSender sender, String address) throws Exception {
        long started = System.nanoTime();
        sender.send(request(address));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofMillis(1_900), Duration.ofSeconds(4));
    }

    private static OtlpMetricsSender.Request request(String address) {
        return OtlpMetricsSender.Request.builder(METRICS).address(address).headers(Map.of()).build();
    }

    @SuppressWarnings("unchecked")
    private static HttpClient respondingClient(List<HttpRequest> sent, int status) throws IOException, InterruptedException {
        HttpClient client = mock(HttpClient.class);
        HttpResponse<Object> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(InputStream.nullInputStream());
        when(client.send(any(), any())).thenAnswer(invocation -> {
            sent.add(invocation.getArgument(0));
            return response;
        });
        return client;
    }
}
