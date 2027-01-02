package com.plasurf.api.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.auth.Retryable;
import com.plasurf.api.support.FakeStorageServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

/**
 * 이미지 처리기와 신고 증빙의 저장소 요청. 근거: plasurf-docs infrastructure/deployment.md "객체 저장소"(uploads 읽기, media 최초 생성과 재시도
 * 확인, evidence 최초 생성)
 */
@DisplayName("Cloud Storage의 이미지 객체")
class CloudStorageObjectsTest {

    /** docker-compose.yml의 storage와 같은 이미지다. 바꿀 때 같이 바꾼다 (REVIEW.md R-12). */
    private static final DockerImageName IMAGE = DockerImageName.parse(
            "fsouza/fake-gcs-server:1.56.1@sha256:797ce226d62f947c009dc40246b30cfb456b8473d8241407f9d6f2c04e4d69ef");

    private static final StorageAccessToken NO_TOKEN_EXPECTED = () -> {
        throw new AssertionError("기본 주소가 아닌데 토큰을 받으려 했다");
    };

    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newHttpClient();
    private final FakeStorageServer server = new FakeStorageServer();

    @AfterEach
    void stopServer() {
        server.close();
    }

    @Test
    @DisplayName("가짜 Cloud Storage에서 없을 때만 만들고, 원본 버전 메타데이터를 읽고, 버전을 지정해 받는다")
    void worksWithFakeCloudStorage() throws Exception {
        try (GenericContainer<?> storage = new GenericContainer<>(IMAGE)
                .withCommand("-scheme", "http", "-port", "4443", "-backend", "memory")
                .withExposedPorts(4443)
                .waitingFor(Wait.forHttp("/storage/v1/b?project=test").forStatusCode(200))) {
            storage.start();
            String base = "http://" + storage.getHost() + ":" + storage.getMappedPort(4443);
            post(base + "/storage/v1/b?project=test", "{\"name\":\"media\"}");
            CloudStorageObjects objects = new CloudStorageObjects(base, json);
            String key = "members/0193.webp";
            byte[] content = {0, 1, 2, '\r', '\n', (byte) 0xff};

            assertThat(objects.stat("media", key, soon())).isEmpty();
            assertThat(objects.create("media", key, content, "image/webp", "private, no-store", Map.of("sourceGeneration", "7"), soon()))
                    .isTrue();
            assertThat(objects.create("media", key, new byte[] {9}, "image/webp", "private, no-store", Map.of("sourceGeneration", "8"),
                    soon())).isFalse();

            var stored = objects.stat("media", key, soon()).orElseThrow();
            assertThat(stored.size()).isEqualTo(content.length);
            assertThat(stored.metadata()).containsEntry("sourceGeneration", "7");
            String raw = get(base + "/storage/v1/b/media/o/members%2F0193.webp");
            assertThat(raw).contains("\"contentType\":\"image/webp\"", "\"cacheControl\":\"private, no-store\"");
            Matcher generation = Pattern.compile("\"generation\":\"([0-9]+)\"").matcher(raw);
            assertThat(generation.find()).isTrue();
            assertThat(objects.download("media", key, generation.group(1), 100, soon())).hasValueSatisfying(
                    bytes -> assertThat(bytes).isEqualTo(content));
            assertThat(objects.download("media", key, generation.group(1), 3, soon())).hasValueSatisfying(
                    bytes -> assertThat(bytes).hasSize(3));
            assertThat(objects.download("media", key, "1", 100, soon())).isEmpty();

            post(base + "/storage/v1/b?project=test", "{\"name\":\"evidence\"}");
            String copied = objects.copy("media", key, "evidence", "reports/a/b.webp", "image/webp", "private, no-store", soon());
            assertThat(objects.download("evidence", "reports/a/b.webp", copied, 100, soon())).hasValueSatisfying(
                    bytes -> assertThat(bytes).isEqualTo(content));
        }
    }

    @Test
    @DisplayName("기본 주소로만 토큰을 보내고, 객체 키는 경로 한 칸으로 인코딩한다")
    void sendsTokenToDefaultAddressOnly() throws Exception {
        List<HttpRequest> sent = new CopyOnWriteArrayList<>();
        HttpClient stub = respondingClient(sent);

        new CloudStorageObjects("", json, stub, () -> "token-1").download("uploads", "members/a", "5", 10, soon());
        new CloudStorageObjects("https://storage.googleapis.com.example.test", json, stub, NO_TOKEN_EXPECTED)
                .download("uploads", "members/a", "5", 10, soon());

        assertThat(sent.get(0).uri()).isEqualTo(
                URI.create("https://storage.googleapis.com/storage/v1/b/uploads/o/members%2Fa?alt=media&generation=5"));
        assertThat(sent.get(0).headers().allValues("Authorization").equals(List.of("Bearer token-1"))).as("토큰 헤더").isTrue();
        assertThat(sent.get(1).headers().firstValue("Authorization").isPresent()).isFalse();
    }

    /** 근거: https://docs.cloud.google.com/storage/docs/json_api/v1/objects/rewrite (요청 주소, ifGenerationMatch, 본문, rewriteToken) */
    @Test
    @DisplayName("복사는 없을 때만 만들고, 메타데이터를 정한 값으로만 두고, 한 번에 끝나지 않으면 받은 토큰으로 이어 간다")
    void continuesUnfinishedCopy() {
        List<String> requests = new CopyOnWriteArrayList<>();
        server.behave(exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath() + "?" + exchange.getRequestURI().getRawQuery()
                    + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respondJson(requests.size() < 3 ? "{\"done\":false,\"rewriteToken\":\"t+/=" + requests.size() + "\"}"
                    : "{\"done\":true,\"resource\":{\"generation\":\"1766800000000001\"}}").handle(exchange);
        });

        String generation = new CloudStorageObjects(server.baseUrl(), json)
                .copy("media", "members/a.webp", "evidence", "reports/x/y.webp", "image/webp", "private, no-store", soon());

        assertThat(generation).isEqualTo("1766800000000001");
        String first = "POST /storage/v1/b/media/o/members%2Fa.webp/rewriteTo/b/evidence/o/reports%2Fx%2Fy.webp?ifGenerationMatch=0";
        assertThat(requests).extracting(request -> request.substring(0, request.indexOf(" {")))
                .containsExactly(first, first + "&rewriteToken=t%2B%2F%3D1", first + "&rewriteToken=t%2B%2F%3D2");
        assertThat(requests).allSatisfy(request -> assertThat(json.readTree(request.substring(request.indexOf(" {"))))
                .isEqualTo(json.readTree("{\"contentType\":\"image/webp\",\"cacheControl\":\"private, no-store\"}")));
    }

    @Test
    @DisplayName("이미 있는 객체에는 복사하지 않고, generation이나 이어 갈 토큰이 없는 응답은 성공으로 보지 않는다")
    void rejectsUnusableCopy() {
        assertThat(copyFailure(FakeStorageServer.respond(412, new byte[0]))).isEqualTo("HTTP_412 true");
        assertThat(copyFailure(FakeStorageServer.respond(404, new byte[0]))).isEqualTo("HTTP_404 true");
        assertThat(copyFailure(respondJson("{\"done\":true,\"resource\":{}}"))).isEqualTo("UNEXPECTED_RESPONSE true");
        assertThat(copyFailure(respondJson("{\"done\":false}"))).isEqualTo("UNEXPECTED_RESPONSE true");
        assertThat(copyFailure(respondJson("<html>"))).endsWith(" true");
    }

    @Test
    @DisplayName("끝나지 않는 복사는 시한에 끊는다")
    void cutsEndlessCopy() {
        server.behave(respondJson("{\"done\":false,\"rewriteToken\":\"t\"}"));
        long started = System.nanoTime();

        assertThat(copyFailure(System.nanoTime() + Duration.ofMillis(500).toNanos())).isEqualTo("TIMEOUT false");

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofMillis(500), Duration.ofSeconds(5));
    }

    private String copyFailure(FakeStorageServer.Behavior behavior) {
        server.behave(behavior);
        return copyFailure(soon());
    }

    private String copyFailure(long deadline) {
        CloudStorageObjects objects = new CloudStorageObjects(server.baseUrl(), json);
        CloudStorageObjects.StorageException thrown = catchThrowableOfType(CloudStorageObjects.StorageException.class,
                () -> objects.copy("media", "members/a.webp", "evidence", "reports/x/y.webp", "image/webp", "private, no-store", deadline));
        return thrown.reason() + " " + thrown.needsAttention();
    }

    private static FakeStorageServer.Behavior respondJson(String body) {
        return FakeStorageServer.respond(200, body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("토큰을 제때 받지 못하면 시한에 끊고 저장소에 보내지 않는다")
    void cutsSlowToken() throws Exception {
        List<HttpRequest> sent = new CopyOnWriteArrayList<>();
        CloudStorageObjects objects = new CloudStorageObjects("", json, respondingClient(sent), () -> {
            try {
                Thread.sleep(30_000);
                return "late";
            } catch (InterruptedException e) {
                throw new IOException("중단됨", e);
            }
        });
        long started = System.nanoTime();

        assertThatThrownBy(() -> objects.download("uploads", "members/a", "5", 10, System.nanoTime() + Duration.ofSeconds(1).toNanos()))
                .isInstanceOfSatisfying(CloudStorageObjects.StorageException.class, e -> assertThat(e.reason()).isEqualTo("TIMEOUT"));

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(8));
        assertThat(sent).isEmpty();
    }

    @Test
    @DisplayName("401, 403과 예상하지 못한 상태는 살펴봐야 하는 실패이고 429, 5xx는 아니다")
    void classifiesFailures() {
        CloudStorageObjects objects = new CloudStorageObjects(server.baseUrl(), json);
        for (int status : List.of(400, 401, 403, 302, 429, 500, 503)) {
            server.behave(FakeStorageServer.respond(status, new byte[0]));

            assertThatThrownBy(() -> objects.download("uploads", "members/a", "5", 10, soon()))
                    .isInstanceOfSatisfying(CloudStorageObjects.StorageException.class, e -> {
                        assertThat(e.reason()).isEqualTo("HTTP_" + status);
                        assertThat(e.needsAttention()).isEqualTo(status != 429 && status < 500);
                    });
        }
    }

    @Test
    @DisplayName("토큰을 받다가 끊긴 것은 기다리면 나을 수 있는 실패이고, 자격 증명을 찾지 못한 것은 살펴봐야 하는 실패다")
    void classifiesTokenFailures() throws Exception {
        assertThat(tokenFailure(new SocketTimeoutException("시간 초과"))).isEqualTo("TOKEN_SocketTimeoutException false");
        assertThat(tokenFailure(new ConnectException("거절"))).isEqualTo("TOKEN_ConnectException false");
        assertThat(tokenFailure(new RetryableTokenException(true))).isEqualTo("TOKEN_RetryableTokenException false");
        assertThat(tokenFailure(new RetryableTokenException(false))).isEqualTo("TOKEN_RetryableTokenException true");
        assertThat(tokenFailure(new IOException("자격 증명 없음"))).isEqualTo("TOKEN_IOException true");
    }

    private String tokenFailure(IOException failure) throws Exception {
        List<HttpRequest> sent = new ArrayList<>();
        CloudStorageObjects objects = new CloudStorageObjects("", json, respondingClient(sent), () -> {
            throw failure;
        });
        CloudStorageObjects.StorageException thrown = catchThrowableOfType(CloudStorageObjects.StorageException.class,
                () -> objects.download("uploads", "members/a", "5", 10, soon()));
        assertThat(sent).isEmpty();
        return thrown.reason() + " " + thrown.needsAttention();
    }

    /** 인증 라이브러리의 GoogleAuthException은 만들 수 없어 같은 인터페이스로 대신한다. */
    private static final class RetryableTokenException extends IOException implements Retryable {

        private final boolean retryable;

        RetryableTokenException(boolean retryable) {
            this.retryable = retryable;
        }

        @Override
        public boolean isRetryable() {
            return retryable;
        }

        @Override
        public int getRetryCount() {
            return 0;
        }
    }

    private static long soon() {
        return System.nanoTime() + Duration.ofSeconds(10).toNanos();
    }

    private static HttpClient respondingClient(List<HttpRequest> sent) throws Exception {
        HttpClient client = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<Object> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenAnswer(call -> new ByteArrayInputStream(new byte[] {1}));
        when(client.send(any(), any())).thenAnswer(call -> {
            sent.add(call.getArgument(0));
            return response;
        });
        return client;
    }

    private void post(String url, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        assertThat(http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
    }

    private String get(String url) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
    }
}
