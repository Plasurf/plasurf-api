package com.plasurf.api.infra.storage;

import static com.plasurf.api.support.FakeStorageServer.respond;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.auth.oauth2.ComputeEngineCredentials;
import com.plasurf.api.infra.storage.LegalDocuments.Result;
import com.plasurf.api.infra.storage.LegalDocuments.Result.Found;
import com.plasurf.api.infra.storage.LegalDocuments.Result.Missing;
import com.plasurf.api.infra.storage.LegalDocuments.Result.TooLarge;
import com.plasurf.api.infra.storage.LegalDocuments.Result.Unavailable;
import com.plasurf.api.support.FakeStorageServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * 기준: plasurf-docs design/api/authentication.md "동의 문서 원문 조회", infrastructure/deployment.md "객체 저장소".
 * 토큰을 기본 주소로만 보내는 것은 문서에 없어 정했다(이슈 #100).
 * 실제 Cloud Storage와 실행 환경의 서비스 계정으로 읽는 것은 여기서 확인하지 못한다.
 */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("Cloud Storage의 동의 문서 원문 읽기")
class CloudStorageLegalDocumentsTest {

    /** docker-compose.yml의 storage와 같은 이미지다. 바꿀 때 같이 바꾼다 (REVIEW.md R-12). */
    private static final DockerImageName IMAGE = DockerImageName.parse(
            "fsouza/fake-gcs-server:1.56.1@sha256:797ce226d62f947c009dc40246b30cfb456b8473d8241407f9d6f2c04e4d69ef");

    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    /** 시간 제한 뒤에 답이 나왔다고 볼 여유. 느린 CI에서도 넘지 않고, 제한이 없으면 반드시 넘는 값이다. */
    private static final Duration LATE = Duration.ofSeconds(8);
    /** 설정할 수 있는 가장 긴 시간. 제한 시간에 걸리면 안 되는 테스트가 쓴다. */
    private static final Duration MAX = Duration.ofSeconds(5);

    private static final StorageAccessToken NO_TOKEN_EXPECTED = () -> {
        throw new AssertionError("기본 주소가 아닌데 토큰을 받으려 했다");
    };

    private final HttpClient http = HttpClient.newHttpClient();
    private final FakeStorageServer server = new FakeStorageServer();

    @AfterEach
    void stopServer() {
        server.close();
    }

    @Test
    @DisplayName("가짜 Cloud Storage에 넣은 파일을 바이트 그대로 읽고, 없는 파일과 없는 버킷은 없음이다")
    void readsFromFakeCloudStorage() throws Exception {
        try (GenericContainer<?> storage = new GenericContainer<>(IMAGE)
                .withCommand("-scheme", "http", "-port", "4443", "-backend", "memory")
                .withExposedPorts(4443)
                .waitingFor(Wait.forHttp("/storage/v1/b?project=test").forStatusCode(200))) {
            storage.start();
            String base = "http://" + storage.getHost() + ":" + storage.getMappedPort(4443);
            post(base + "/storage/v1/b?project=test", "application/json", "{\"name\":\"legal\"}".getBytes(StandardCharsets.UTF_8));
            CloudStorageLegalDocuments documents = documents(base, "legal", Duration.ofSeconds(5));

            for (String key : List.of("terms/2026-01.md", "a b/약관 1.md", "p+q?r#s&t%2Fu.md")) {
                byte[] body = ("\uFEFF" + key + "\r\n🏄 \n").getBytes(StandardCharsets.UTF_8);
                post(base + "/upload/storage/v1/b/legal/o?uploadType=media&name=" + URLEncoder.encode(key, StandardCharsets.UTF_8),
                        "text/markdown", body);

                assertThat(documents.read(key)).as(key).isInstanceOfSatisfying(Found.class,
                        found -> assertThat(found.content()).as(key).isEqualTo(body));
            }
            assertThat(documents.read("none.md")).isEqualTo(new Missing());
            assertThat(documents(base, "other", Duration.ofSeconds(5)).read("terms/2026-01.md")).isEqualTo(new Missing());
        }
    }

    /** 가짜 저장소는 '/'를 인코딩하지 않아도 200을 줘서, 실제 저장소에 보낼 주소를 직접 본다(2026-12-23 공개 버킷으로 확인: 그대로 보내면 404). */
    @Test
    @DisplayName("기본 주소로는 토큰을 싣고, 객체 키는 경로 한 칸으로 인코딩한다")
    void sendsTokenToDefaultAddress() throws Exception {
        AtomicReference<HttpRequest> sent = new AtomicReference<>();
        HttpClient stub = respondingClient(sent);

        Result result = new CloudStorageLegalDocuments("", "legal", TIMEOUT, stub, () -> "token-1").read("terms/2026 01+가.md");

        assertThat(result).isInstanceOf(Found.class);
        assertThat(sent.get().uri()).isEqualTo(URI.create(
                "https://storage.googleapis.com/storage/v1/b/legal/o/terms%2F2026%2001%2B%EA%B0%80.md?alt=media"));
        assertThat(sent.get().headers().allValues("Authorization").equals(List.of("Bearer token-1"))).as("토큰 헤더").isTrue();
    }

    @Test
    @DisplayName("기본 주소가 아니면 토큰을 받지도 보내지도 않는다. 호스트가 비슷하거나 http여도 같다")
    void sendsNoTokenElsewhere() throws Exception {
        for (String base : List.of("http://127.0.0.1:4443", "http://storage.googleapis.com", "https://storage.googleapis.com:8443",
                "https://storage.googleapis.com.example.test")) {
            AtomicReference<HttpRequest> sent = new AtomicReference<>();

            Result result = new CloudStorageLegalDocuments(base, "legal", TIMEOUT, respondingClient(sent), NO_TOKEN_EXPECTED).read("a.md");

            assertThat(result).as(base).isInstanceOf(Found.class);
            assertThat(sent.get().headers().firstValue("Authorization").isPresent()).as(base).isFalse();
        }
    }

    @Test
    @DisplayName("저장소가 다른 주소로 보내도 따라가지 않는다")
    void doesNotFollowRedirect() {
        AtomicBoolean followed = new AtomicBoolean();
        server.behave(exchange -> {
            if (exchange.getRequestURI().getPath().equals("/elsewhere")) {
                followed.set(true);
            }
            exchange.getResponseHeaders().set("Location", server.baseUrl() + "/elsewhere");
            exchange.sendResponseHeaders(302, -1);
        });

        // 앱이 쓰는 생성자로 만든다. HTTP 클라이언트 설정까지 본다.
        Result result = new CloudStorageLegalDocuments(server.baseUrl(), "legal", MAX).read("a.md");

        assertThat(result).isEqualTo(new Unavailable("HTTP_302"));
        assertThat(followed).isFalse();
    }

    @Test
    @DisplayName("404가 아닌 4xx와 5xx, 접속 실패는 읽지 못함이고 종류만 알려 준다")
    void reportsFailures() throws Exception {
        for (int status : List.of(400, 401, 403, 429, 500, 503)) {
            server.behave(respond(status, "내부 정보".getBytes(StandardCharsets.UTF_8)));

            assertThat(documents(server.baseUrl(), "legal", MAX).read("a.md")).isEqualTo(new Unavailable("HTTP_" + status));
        }
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        assertThat(documents("http://127.0.0.1:" + closedPort, "legal", MAX).read("a.md")).isEqualTo(new Unavailable("ConnectException"));
    }

    /**
     * 기준: plasurf-docs infrastructure/deployment.md "객체 저장소"(파일 하나에 최대 1 MiB).
     * 끝나지 않는 본문을 보내, 다 받은 뒤가 아니라 받는 도중에 끊는지 본다. 다 받으려 하면 TIMEOUT이 된다.
     */
    @Test
    @DisplayName("1 MiB까지는 읽고, 한 바이트라도 넘으면 다 받지 않고 크기 초과로 끊는다")
    void limitsSize() {
        int limit = 1024 * 1024;
        server.behave(respond(200, new byte[limit]));
        Result atLimit = documents(server.baseUrl(), "legal", MAX).read("a.md");
        server.behave(respond(200, new byte[limit + 1]));
        Result over = documents(server.baseUrl(), "legal", MAX).read("a.md");
        server.behave(server.endlessBody());
        Result endless = documents(server.baseUrl(), "legal", MAX).read("a.md");

        assertThat(atLimit).isInstanceOfSatisfying(Found.class, found -> assertThat(found.content().length).isEqualTo(limit));
        assertThat(over).isEqualTo(new TooLarge());
        assertThat(endless).isEqualTo(new TooLarge());
    }

    @Test
    @DisplayName("오류 응답의 본문이 끝나지 않아도 본문을 기다리지 않는다")
    void ignoresErrorBody() {
        server.behave(server.hangInBody(500, new byte[100]));

        assertThat(documents(server.baseUrl(), "legal", MAX).read("a.md")).isEqualTo(new Unavailable("HTTP_500"));
    }

    @Test
    @DisplayName("자격 증명 파일을 지정했는데 읽지 못하면 다른 계정으로 바꾸지 않고 실패한다. 지정하지 않았으면 실행 환경의 서비스 계정을 쓴다")
    void fallsBackOnlyWithoutExplicitCredentials() throws Exception {
        StorageAccessToken.ApplicationDefault.Lookup failing = () -> {
            throw new IOException("읽지 못함");
        };

        assertThatThrownBy(() -> StorageAccessToken.ApplicationDefault.find("/none/key.json", failing)).isInstanceOf(IOException.class);
        assertThat(StorageAccessToken.ApplicationDefault.find(null, failing)).isInstanceOf(ComputeEngineCredentials.class);
        assertThat(StorageAccessToken.ApplicationDefault.find("", failing)).isInstanceOf(ComputeEngineCredentials.class);
    }

    @Test
    @DisplayName("응답을 시작하지 않거나 본문 도중에 멈추면 제한 시간에 끊는다")
    void cutsHangingResponse() {
        for (FakeStorageServer.Behavior behavior : List.of(server.hang(), server.hangInBody(new byte[100]))) {
            server.behave(behavior);
            long started = System.nanoTime();

            Result result = readWithin(LATE, documents(server.baseUrl(), "legal", TIMEOUT));

            assertThat(result).isEqualTo(new Unavailable("TIMEOUT"));
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(TIMEOUT, LATE);
        }
    }

    /**
     * 가설: 제한이 없으면 저장소가 멈춘 동안 요청 스레드가 읽기마다 하나씩 묶인다.
     * 자리가 다 찬 뒤의 요청은 제한 시간을 기다리지 않아야 하고, 묶였던 자리는 끝나면 돌아와야 한다.
     */
    @Test
    @DisplayName("20개가 읽는 중이면 다음 요청은 기다리지 않고 읽지 못함이고, 끝나면 다시 읽는다")
    void limitsConcurrentReads() throws Exception {
        CountDownLatch arrived = new CountDownLatch(20);
        CountDownLatch open = new CountDownLatch(1);
        server.behave(exchange -> {
            arrived.countDown();
            try {
                open.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(200, new byte[] {1}).handle(exchange);
        });
        LegalDocuments documents = documents(server.baseUrl(), "legal", MAX);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Result>> reading = new ArrayList<>();
            Result rejected;
            long waited;
            try {
                for (int i = 0; i < 20; i++) {
                    reading.add(pool.submit(() -> documents.read("a.md")));
                }
                assertThat(arrived.await(4, TimeUnit.SECONDS)).as("20개가 모두 저장소에 닿았다").isTrue();
                long started = System.nanoTime();
                rejected = documents.read("a.md");
                waited = System.nanoTime() - started;
            } finally {
                open.countDown();
            }

            assertThat(rejected).isEqualTo(new Unavailable("TOO_MANY_READS"));
            assertThat(Duration.ofNanos(waited)).isLessThan(Duration.ofSeconds(1));
            for (Future<Result> result : reading) {
                assertThat(result.get(10, TimeUnit.SECONDS)).isInstanceOf(Found.class);
            }
        }
        assertThat(documents.read("a.md")).isInstanceOf(Found.class);
    }

    @Test
    @DisplayName("제한 시간에 끊긴 읽기도 자리를 돌려준다")
    void releasesPermitAfterTimeout() throws Exception {
        LegalDocuments documents = documents(server.baseUrl(), "legal", TIMEOUT);
        server.behave(server.hang());
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Result>> reading = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                reading.add(pool.submit(() -> documents.read("a.md")));
            }
            for (Future<Result> result : reading) {
                assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo(new Unavailable("TIMEOUT"));
            }
        }
        server.behave(respond(200, new byte[] {1}));

        assertThat(documents.read("a.md")).isInstanceOf(Found.class);
    }

    @Test
    @DisplayName("토큰 발급이 멈춰도 제한 시간에 끊고, 발급에 실패하면 예외 종류만 알려 준다")
    void cutsHangingToken() throws Exception {
        HttpClient stub = respondingClient(new AtomicReference<>());

        Result hanging = readWithin(LATE, new CloudStorageLegalDocuments("", "legal", TIMEOUT, stub, () -> sleep(Duration.ofMinutes(1))));
        Result failing = new CloudStorageLegalDocuments("", "legal", MAX, stub, () -> {
            throw new IOException("비밀이 든 메시지");
        }).read("a.md");

        assertThat(hanging).isEqualTo(new Unavailable("TIMEOUT"));
        assertThat(failing).isEqualTo(new Unavailable("TOKEN_IOException"));
    }

    /** 단계마다 제한을 따로 두면 통과하지 못한다. 토큰 0.7초와 응답 0.7초는 각각 1초보다 짧지만 합은 길다. */
    @Test
    @DisplayName("제한 시간은 토큰 발급과 파일 받기를 합친 시간이다")
    void timeoutCoversBothSteps() throws Exception {
        Duration step = Duration.ofMillis(700);
        HttpClient slow = mock(HttpClient.class);
        HttpResponse<Object> response = okResponse();
        when(slow.send(any(), any())).thenAnswer(call -> {
            sleep(step);
            return response;
        });

        Result result = new CloudStorageLegalDocuments("", "legal", TIMEOUT, slow, () -> sleep(step)).read("a.md");

        assertThat(result).isEqualTo(new Unavailable("TIMEOUT"));
    }

    @Test
    @DisplayName("버킷 설정이 비어 있으면 시작할 때 WARN을 한 번 남기고, 읽을 때마다 읽지 못함이다")
    void startsWithoutBucket(CapturedOutput output) {
        LegalDocuments documents = new CloudStorageLegalDocuments("", " ", TIMEOUT);

        assertThat(documents.read("a.md")).isEqualTo(new Unavailable("BUCKET_NOT_CONFIGURED"));
        assertThat(documents.read("a.md")).isEqualTo(new Unavailable("BUCKET_NOT_CONFIGURED"));
        long warnings = output.getAll().lines().filter(line -> line.contains("WARN") && line.contains("plasurf.storage.legal-bucket")).count();
        assertThat(warnings).isEqualTo(1);
    }

    @Test
    @DisplayName("저장소 주소가 스킴://호스트[:포트]가 아니면 시작할 때 실패한다")
    void rejectsBadBaseUrl() {
        for (String base : List.of("localhost:4443", "ftp://storage.test", "http://storage.test/", "http://storage.test/path",
                "http://storage.test?a=1", "http://user@storage.test", "not a url")) {
            assertThatThrownBy(() -> new CloudStorageLegalDocuments(base, "legal", TIMEOUT)).as(base).isInstanceOf(IllegalStateException.class);
        }
        assertThatCode(() -> new CloudStorageLegalDocuments("http://storage.test:4443", "legal", TIMEOUT)).doesNotThrowAnyException();
    }

    /** 기준: plasurf-docs infrastructure/deployment.md "객체 저장소"(합쳐 최대 5초) */
    @Test
    @DisplayName("제한 시간은 5초까지만 설정할 수 있고, 넘거나 1ms보다 짧으면 시작할 때 실패한다")
    void rejectsBadTimeout() {
        for (Duration bad : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofNanos(1), MAX.plusNanos(1), Duration.ofSeconds(30))) {
            assertThatThrownBy(() -> new CloudStorageLegalDocuments("", "legal", bad)).as(bad.toString()).isInstanceOf(IllegalStateException.class);
        }
        assertThatCode(() -> new CloudStorageLegalDocuments("", "legal", MAX)).doesNotThrowAnyException();
        assertThatCode(() -> new CloudStorageLegalDocuments("", "legal", Duration.ofMillis(1))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("application-api.yml은 환경 변수가 없으면 실제 Cloud Storage 주소, 빈 버킷, 5초다")
    void apiProfileDefaults() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new YamlPropertySourceLoader().load("api", new ClassPathResource("application-api.yml")).getFirst());

        assertThat(env.getProperty("plasurf.storage.base-url")).isEqualTo(CloudStorageLegalDocuments.DEFAULT_BASE_URL);
        assertThat(env.getProperty("plasurf.storage.legal-bucket")).isEmpty();
        assertThat(env.getProperty("plasurf.storage.read-timeout")).isEqualTo("5s");
        // 로그 수준을 올려도 토큰 응답이 찍히지 않게 꺼 둔 설정이다.
        assertThat(env.getProperty("logging.level.com.google.api.client.http")).isEqualTo("OFF");
    }

    private CloudStorageLegalDocuments documents(String baseUrl, String bucket, Duration timeout) {
        return new CloudStorageLegalDocuments(baseUrl, bucket, timeout, http, NO_TOKEN_EXPECTED);
    }

    /** 시간 제한이 없어지면 테스트가 끝없이 걸리므로 밖에서 한 번 더 끊는다. */
    private static Result readWithin(Duration limit, LegalDocuments documents) {
        return org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(limit, () -> documents.read("a.md"));
    }

    private static HttpClient respondingClient(AtomicReference<HttpRequest> sent) throws Exception {
        HttpClient client = mock(HttpClient.class);
        HttpResponse<Object> response = okResponse();
        when(client.send(any(), any())).thenAnswer(call -> {
            sent.set(call.getArgument(0));
            return response;
        });
        return client;
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<Object> okResponse() {
        HttpResponse<Object> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenAnswer(call -> new ByteArrayInputStream(new byte[] {1}));
        return response;
    }

    private static String sleep(Duration duration) throws IOException {
        try {
            Thread.sleep(duration);
            return "token-1";
        } catch (InterruptedException e) {
            throw new IOException("중단됨", e);
        }
    }

    private void post(String url, String contentType, byte[] body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", contentType).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        assertThat(http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
    }
}
