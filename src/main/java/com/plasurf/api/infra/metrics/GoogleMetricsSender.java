package com.plasurf.api.infra.metrics;

import com.plasurf.api.infra.storage.StorageAccessToken;
import io.micrometer.registry.otlp.OtlpMetricsSender;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OTLP 지표를 Google Telemetry API에 보낸다. 만료되는 토큰을 요청마다 넣으려고 Boot의 전송기를 바꿔 끼운다.
 * 근거: plasurf-docs infrastructure/operations.md "수집 방식"
 *
 * 다시 보내지 않는다. 누적값이라 다음 전송에서 메워진다. 앞 전송이 끝나기 전에 다음 전송을 시작하지 않는 것은 Micrometer(PushMeterRegistry)가 맡는다.
 *
 * 주의: {@link #send}는 예외를 던지지 않는다. 던지면 Micrometer 안의 전송 라이브러리가 예외를 스택까지 로그에 남겨, 실패가 이어지는 동안
 * 전송마다 쌓이고 예외 메시지의 값이 남을 수 있다(micrometer-registry-otlp 1.18.0, HttpExporter.onError). 여기서 종류만 한 줄 남긴다.
 * 그래서 Micrometer는 실패도 성공으로 알지만, 그 결과를 쓰는 곳은 없다.
 */
class GoogleMetricsSender implements OtlpMetricsSender {

    static final String DEFAULT_URL = "https://telemetry.googleapis.com/v1/metrics";
    /** 근거: https://docs.cloud.google.com/stackdriver/docs/reference/telemetry/v1.metrics.post "Authorization scopes" (2026-12-28 확인) */
    static final String SCOPE = "https://www.googleapis.com/auth/monitoring.write";

    /**
     * 토큰 발급부터 응답을 다 받을 때까지. 끊겨도 누적값이라 다음 전송에서 메워지므로 짧게 둔다.
     * 주의: 종료할 때 마지막 전송이 웹 서버와 재설정 메일 대기열(최대 8초)의 마무리보다 먼저 돈다. Cloud Run은 종료 신호 10초 뒤 강제로 끈다.
     */
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    private static final int EMPTY_RESPONSE_BYTES = 2;

    private static final Logger log = LoggerFactory.getLogger(GoogleMetricsSender.class);

    private final HttpClient http;
    private final StorageAccessToken accessToken;

    GoogleMetricsSender(HttpClient http, StorageAccessToken accessToken) {
        this.http = http;
        this.accessToken = accessToken;
    }

    /** 요청 전체를 따로 띄우고 시한까지만 기다린다. 이유는 infra/storage/CloudStorageObjects의 send와 같다. */
    @Override
    public void send(Request request) {
        FutureTask<String> task = new FutureTask<>(() -> exchange(request));
        Thread.ofVirtual().name("metrics-send").start(task);
        try {
            String problem = task.get(TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
            if (problem != null) {
                failed(problem);
            }
        } catch (TimeoutException e) {
            task.cancel(true);
            failed("TIMEOUT");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            task.cancel(true);
            failed("INTERRUPTED");
        } catch (ExecutionException e) {
            // 예외 메시지와 원인에는 주소, 헤더, 응답 내용이 들어 있을 수 있어 종류만 적는다.
            failed(e.getCause() instanceof TokenException token ? token.reason : e.getCause().getClass().getSimpleName());
        }
    }

    private static void failed(String reason) {
        log.warn("지표를 보내지 못했다: reason={}", reason);
    }

    /** @return 모두 받아들였으면 null, 아니면 로그에 적을 이유 */
    private String exchange(Request request) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(request.getAddress()))
                .POST(HttpRequest.BodyPublishers.ofByteArray(request.getMetricsData()));
        request.getHeaders().forEach(builder::setHeader);
        builder.setHeader("Content-Type", "application/x-protobuf");
        // 토큰은 기본 주소로만 보낸다(infra/storage/CloudStorageObjects와 같은 규칙).
        if (DEFAULT_URL.equals(request.getAddress())) {
            builder.setHeader("Authorization", "Bearer " + token());
            // 토큰 발급 중에는 인터럽트가 통하지 않을 수 있다. 시한이 지났으면 보내지 않는다.
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
        }
        HttpResponse<InputStream> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() / 100 != 2) {
                return "HTTP_" + response.statusCode();
            }
            // 일부 값만 거절해도 200이고, 그때만 본문(partial_success)에 내용이 있다. 비었으면 0바이트나 2바이트다. 내용은 남기지 않는다.
            // 근거: https://opentelemetry.io/docs/specs/otlp/ "Partial Success"
            return body.readNBytes(EMPTY_RESPONSE_BYTES + 1).length > EMPTY_RESPONSE_BYTES ? "PARTIALLY_REJECTED" : null;
        }
    }

    private String token() {
        try {
            return accessToken.get();
        } catch (IOException | RuntimeException e) {
            throw new TokenException("TOKEN_" + e.getClass().getSimpleName());
        }
    }

    private static final class TokenException extends RuntimeException {

        private final String reason;

        private TokenException(String reason) {
            super(reason, null, false, false);
            this.reason = reason;
        }
    }
}
