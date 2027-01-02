package com.plasurf.api.infra.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.plasurf.api.infra.metrics.MemberMetrics;
import com.plasurf.api.support.LogCheck;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 가짜 서버로 Resend 접수 판정을 확인한다. 실제 Resend는 부르지 않는다.
 *
 * 근거: plasurf-docs design/authentication.md "이메일 확인과 발송", infrastructure/operations.md "앱에서 보내는 지표"
 */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("Resend 인증 코드 발송")
class ResendEmailCodeSenderTest {

    private static final String API_KEY = "test-only-resend-key";
    private static final String EMAIL = "user@example.com";
    private static final String CODE = "482913";
    private static final String LINK = "https://plasurf.com/password/reset#token=" + "a".repeat(64);
    private static final String ACCEPTED_BODY = "{\"id\":\"49a3999c-0ce1-4ea6-ab68-afcd6dc2e794\"}";
    private static final String LIMIT_METRIC = "plasurf.mail.provider_limit_exceeded";

    private final JsonMapper json = JsonMapper.builder().build();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MemberMetrics metrics = new MemberMetrics(registry);
    private final List<Received> requests = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile int status = 200;
    private volatile String body = ACCEPTED_BODY;
    private volatile boolean silent;
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::answer);
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    @Test
    @DisplayName("운영 주소는 Resend 발송 API다")
    void usesResendEndpoint() {
        assertThat(ResendEmailCodeSender.ENDPOINT).isEqualTo(URI.create("https://api.resend.com/emails"));
    }

    @Test
    @DisplayName("키와 발신 주소, 글자 본문만 담아 한 번 보내고, 이메일 id를 받으면 접수다")
    void sendsRequest() {
        EmailSendResult result = sender().send(EMAIL, CODE);

        assertThat(result).isEqualTo(EmailSendResult.ACCEPTED);
        assertThat(requests).hasSize(1);
        Received request = requests.getFirst();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/emails");
        assertThat(request.authorization()).isEqualTo("Bearer " + API_KEY);
        assertThat(request.contentType()).isEqualTo("application/json");
        // User-Agent가 없으면 Resend가 403으로 거절한다.
        assertThat(request.userAgent()).isNotBlank();
        assertThat(request.idempotencyKey()).isNull();
        assertThat(request.body()).isEqualTo(json.valueToTree(Map.of(
                "from", "no-reply@plasurf.com",
                "to", List.of(EMAIL),
                "subject", "[Plasurf] 이메일 인증 코드",
                "text", "Plasurf 인증 코드는 482913 입니다. 10분 동안 사용할 수 있어요. 요청하지 않았다면 이 메일을 무시해 주세요.")));
    }

    @Test
    @DisplayName("네 용도의 제목과 본문이 SMTP 발송기와 같다")
    void sendsSameWordingAsSmtp() {
        ResendEmailCodeSender sender = sender();

        sender.send(EmailCodePurpose.PROFILE_DELETE, EMAIL, CODE);
        sender.send(EmailCodePurpose.WITHDRAWAL_REQUEST, EMAIL, CODE);
        sender.send(EmailCodePurpose.PASSWORD_RESET, EMAIL, LINK);

        assertThat(requests).extracting(r -> r.body().get("subject").asString(), r -> r.body().get("text").asString())
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("[Plasurf] 프로필 삭제 인증 코드",
                                "Plasurf 프로필 삭제 인증 코드는 482913 입니다. 10분 동안 사용할 수 있어요. "
                                        + "요청하지 않았다면 이 메일을 무시하고, 코드를 다른 사람에게 알려 주지 마세요."),
                        org.assertj.core.groups.Tuple.tuple("[Plasurf] 계정 탈퇴 인증 코드",
                                "Plasurf 계정 탈퇴 인증 코드는 482913 입니다. 10분 동안 사용할 수 있어요. "
                                        + "요청하지 않았다면 이 메일을 무시하고, 코드를 다른 사람에게 알려 주지 마세요."),
                        org.assertj.core.groups.Tuple.tuple("[Plasurf] 비밀번호 설정 링크",
                                "아래 링크에서 Plasurf 비밀번호를 설정해 주세요. 링크는 최대 30분 동안 사용할 수 있어요.\n\n" + LINK
                                        + "\n\n요청하지 않았다면 이 메일을 무시해 주세요."));
    }

    @Test
    @DisplayName("4xx는 429를 포함해 실패, 5xx와 리다이렉트는 접수 미확인이고, 따라가거나 다시 보내지 않는다")
    void classifiesStatus() {
        Map.of(400, EmailSendResult.FAILED, 401, EmailSendResult.FAILED, 403, EmailSendResult.FAILED,
                422, EmailSendResult.FAILED, 429, EmailSendResult.FAILED, 500, EmailSendResult.UNCONFIRMED,
                503, EmailSendResult.UNCONFIRMED, 302, EmailSendResult.UNCONFIRMED, 307, EmailSendResult.UNCONFIRMED)
                .forEach((code, expected) -> {
                    requests.clear();
                    status = code;

                    assertThat(sender().send(EMAIL, CODE)).as("%d", code).isEqualTo(expected);
                    assertThat(requests).as("%d", code).hasSize(1);
                });
    }

    @Test
    @DisplayName("2xx여도 비어 있지 않은 문자열 id가 없으면 접수 미확인이다")
    void successWithoutId() {
        for (String answer : List.of("", "{}", "[]", "not json", "{\"id\":", "{\"id\":null}", "{\"id\":\"\"}",
                "{\"id\":\" \"}", "{\"id\":1}")) {
            body = answer;

            assertThat(sender().send(EMAIL, CODE)).as(answer).isEqualTo(EmailSendResult.UNCONFIRMED);
        }
    }

    @Test
    @DisplayName("본문이 끊기거나 늦어도 4xx는 바로 실패고, 끊긴 2xx는 접수 미확인이다")
    void classifiesIncompleteBody() throws Exception {
        for (Incomplete incomplete : List.of(new Incomplete(403, true, EmailSendResult.FAILED),
                new Incomplete(403, false, EmailSendResult.FAILED), new Incomplete(429, true, EmailSendResult.FAILED),
                new Incomplete(429, false, EmailSendResult.FAILED), new Incomplete(200, true, EmailSendResult.UNCONFIRMED))) {
            try (RawServer raw = new RawServer(incomplete.status(), "{\"id\":", incomplete.disconnect())) {
                long started = System.nanoTime();

                EmailSendResult result = sender(raw.uri()).send(EMAIL, CODE);

                assertThat(result).as(incomplete.toString()).isEqualTo(incomplete.expected());
                assertThat(Duration.ofNanos(System.nanoTime() - started)).as(incomplete.toString())
                        .isLessThan(Duration.ofSeconds(1));
            }
        }
    }

    @Test
    @DisplayName("429의 한도 코드는 용도와 종류별로 한 번 센다")
    void countsProviderLimits() throws InterruptedException {
        status = 429;
        for (Map.Entry<String, String> limit : Map.of("rate_limit_exceeded", "REQUEST_RATE",
                "daily_quota_exceeded", "DAILY_QUOTA", "monthly_quota_exceeded", "MONTHLY_QUOTA").entrySet()) {
            body = "{\"statusCode\":429,\"name\":\"" + limit.getKey() + "\",\"message\":\"거절\"}";
            Counter counter = registry.get(LIMIT_METRIC).tags("realm", "MEMBER", "purpose", "PROFILE_DELETE",
                    "limit_type", limit.getValue()).counter();

            assertThat(sender().send(EmailCodePurpose.PROFILE_DELETE, EMAIL, CODE)).isEqualTo(EmailSendResult.FAILED);

            await(() -> counter.count() > 0);
            assertThat(counter.count()).as(limit.getKey()).isEqualTo(1);
        }
        Thread.sleep(300);
        assertThat(limitTotal()).isEqualTo(3);
    }

    @Test
    @DisplayName("모르는 코드, 읽지 못한 본문, 16KB를 넘는 본문, 429가 아닌 응답은 세지 않는다")
    void ignoresOtherAnswers() throws InterruptedException {
        status = 429;
        for (String answer : List.of("{\"name\":\"some_error\"}", "{\"name\":1}", "[\"rate_limit_exceeded\"]", "not json", "",
                "{\"message\":\"" + "a".repeat(20_000) + "\",\"name\":\"rate_limit_exceeded\"}")) {
            body = answer;
            sender().send(EMAIL, CODE);
        }
        body = "{\"name\":\"daily_quota_exceeded\"}";
        for (int other : List.of(200, 403, 500)) {
            status = other;
            sender().send(EMAIL, CODE);
        }

        Thread.sleep(1000);
        assertThat(limitTotal()).isZero();
    }

    @Test
    @DisplayName("429의 본문이 멈추면 바로 실패로 답하고, 뒤에서 읽기를 끊어 연결을 닫는다")
    void cutsStalledLimitBody() throws Exception {
        try (RawServer raw = new RawServer(429, "{\"name\":\"rate_limit_exceeded\"", false)) {
            EmailSendResult result = delivery(sender(raw.uri()), Duration.ofSeconds(1)).deliver(EMAIL, CODE);

            assertThat(result).isEqualTo(EmailSendResult.FAILED);
            assertThat(raw.clientClosed.await(1, TimeUnit.SECONDS)).as("2초 전에는 읽는다").isFalse();
            assertThat(raw.clientClosed.await(5, TimeUnit.SECONDS)).as("2초 뒤에는 끊는다").isTrue();
            assertThat(limitTotal()).isZero();
        }
    }

    @Test
    @DisplayName("성공 응답의 본문이 멈추면 제한 시간에 접수 미확인으로 끝나고 연결을 닫는다")
    void cutsStalledSuccessBody() throws Exception {
        try (RawServer raw = new RawServer(200, "{\"id\":", false)) {
            EmailSendResult result = delivery(sender(raw.uri()), Duration.ofMillis(500)).deliver(EMAIL, CODE);

            assertThat(result).isEqualTo(EmailSendResult.UNCONFIRMED);
            assertThat(raw.clientClosed.await(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    @DisplayName("헤더나 본문을 기다리다 중단되면 접수 미확인으로 답하고 중단 표시를 남긴다")
    void keepsInterrupt() throws Exception {
        try (RawServer noHeader = new RawServer(0, "", false); RawServer noBody = new RawServer(200, "{\"id\":", false)) {
            for (RawServer raw : List.of(noHeader, noBody)) {
                AtomicReference<EmailSendResult> result = new AtomicReference<>();
                AtomicReference<Boolean> interrupted = new AtomicReference<>();
                Thread thread = Thread.ofVirtual().start(() -> {
                    result.set(sender(raw.uri()).send(EMAIL, CODE));
                    interrupted.set(Thread.currentThread().isInterrupted());
                });
                assertThat(raw.received.await(5, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(200);

                thread.interrupt();

                assertThat(thread.join(Duration.ofSeconds(3))).isTrue();
                assertThat(result.get()).isEqualTo(EmailSendResult.UNCONFIRMED);
                assertThat(interrupted.get()).isTrue();
            }
        }
    }

    @Test
    @DisplayName("연결을 거부당하면 실패다")
    void failsWhenRefused() throws IOException {
        assertThat(sender(closedPort()).send(EMAIL, CODE)).isEqualTo(EmailSendResult.FAILED);
    }

    @Test
    @DisplayName("TLS 협상에 실패하면 실패다")
    void failsWhenHandshakeFails() throws Exception {
        // 서버가 handshake_failure 경고를 보내는 경우와 아무 답 없이 끊는 경우
        for (boolean sendsAlert : List.of(true, false)) {
            try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                Thread.ofVirtual().start(() -> {
                    try (Socket client = socket.accept()) {
                        client.getInputStream().read(new byte[64 * 1024]);
                        if (sendsAlert) {
                            client.getOutputStream().write(new byte[] {0x15, 0x03, 0x03, 0x00, 0x02, 0x02, 0x28});
                        }
                    } catch (IOException ignored) {
                        // 클라이언트가 먼저 끊은 것이다.
                    }
                });
                URI https = URI.create("https://127.0.0.1:" + socket.getLocalPort() + "/emails");

                assertThat(sender(https).send(EMAIL, CODE)).as("경고 전송=" + sendsAlert).isEqualTo(EmailSendResult.FAILED);
            }
        }
    }

    @Test
    @DisplayName("연결 거부, 연결 시간 초과, TLS 협상 실패만 요청을 넘기지 않은 것으로 본다")
    void knowsWhatWasNeverSent() {
        assertThat(ResendEmailCodeSender.neverSent(new ConnectException())).isTrue();
        assertThat(ResendEmailCodeSender.neverSent(new HttpConnectTimeoutException("x"))).isTrue();
        assertThat(ResendEmailCodeSender.neverSent(new SSLHandshakeException("x"))).isTrue();
        assertThat(ResendEmailCodeSender.neverSent(new HttpTimeoutException("x"))).isFalse();
        assertThat(ResendEmailCodeSender.neverSent(new SocketException("Connection reset"))).isFalse();
        assertThat(ResendEmailCodeSender.neverSent(new IOException())).isFalse();
    }

    @Test
    @DisplayName("요청을 넘긴 뒤 답 없이 끊기면 접수 미확인이고, 다시 보내지 않는다")
    void unconfirmedWhenDropped() throws IOException {
        AtomicInteger connections = new AtomicInteger();
        try (ServerSocket socket = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                while (!socket.isClosed()) {
                    try (Socket client = socket.accept()) {
                        connections.incrementAndGet();
                        client.getInputStream().read(new byte[64 * 1024]);
                    } catch (IOException ignored) {
                        // 테스트가 서버를 닫았다.
                    }
                }
            });

            assertThat(sender(uri(socket.getLocalPort())).send(EMAIL, CODE)).isEqualTo(EmailSendResult.UNCONFIRMED);
            assertThat(connections).hasValue(1);
        }
    }

    @Test
    @DisplayName("응답 시간이 지나면 접수 미확인이다")
    void unconfirmedWhenSlow() {
        silent = true;

        assertThat(sender(uri(server.getAddress().getPort()), Duration.ofMillis(300)).send(EMAIL, CODE))
                .isEqualTo(EmailSendResult.UNCONFIRMED);
    }

    @Test
    @DisplayName("실패 경로의 로그에는 결과, 상태 코드, 예외 종류만 남고 주소, 코드, 링크, 키, 응답 본문은 없다")
    void logsNoSecrets(CapturedOutput output) throws IOException {
        LogCheck log = LogCheck.fromNow(output);
        body = "{\"name\":\"validation_error\",\"message\":\"only to " + EMAIL + " " + CODE + " " + API_KEY + "\"}";

        for (int code : List.of(200, 307, 403, 429, 500)) {
            status = code;
            delivery(sender(), Duration.ofSeconds(5)).deliver(EmailCodePurpose.PASSWORD_RESET, EMAIL, LINK);
            delivery(sender(), Duration.ofSeconds(5)).deliver(EMAIL, CODE);
        }
        delivery(sender(closedPort()), Duration.ofSeconds(5)).deliver(EMAIL, CODE);
        silent = true;
        delivery(sender(uri(server.getAddress().getPort()), Duration.ofMillis(300)), Duration.ofSeconds(5)).deliver(EMAIL, CODE);

        log.hasLine("WARN", "result=UNCONFIRMED", "http=200")
                .hasLine("WARN", "result=UNCONFIRMED", "http=307")
                .hasLine("WARN", "result=FAILED", "http=403")
                .hasLine("WARN", "result=FAILED", "http=429")
                .hasLine("WARN", "result=UNCONFIRMED", "http=500")
                .hasLine("WARN", "result=FAILED", "cause=java.net.ConnectException")
                .hasLine("WARN", "result=UNCONFIRMED", "cause=java.net.http.HttpTimeoutException")
                .lacks("이메일", EMAIL)
                .lacksCode("코드", CODE)
                .lacks("링크", LINK)
                .lacks("링크 토큰", "a".repeat(64))
                .lacks("키", API_KEY)
                .lacks("응답의 오류 이름", "validation_error")
                .lacks("응답의 오류 설명", "only to");
    }

    @Test
    @DisplayName("resend를 골랐는데 키가 비었거나 헤더에 넣을 수 없으면 시작하지 않고, 메시지와 로그에 값이 없다")
    void rejectsBadKey(CapturedOutput output) {
        for (String key : List.of("", "   ", "re_secret\n", "re_secret key", "re_secret\tkey", "re_secret키")) {
            LogCheck log = LogCheck.fromNow(output);

            Throwable thrown = catchThrowable(() -> start("resend", key).close());

            assertThat(thrown).as("시작 실패").isNotNull().hasStackTraceContaining("PLASURF_RESEND_API_KEY");
            for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
                assertThat(String.valueOf(cause.getMessage()).contains("re_secret")).as("예외 메시지에 키").isFalse();
            }
            log.lacks("키", "re_secret");
        }
    }

    @Test
    @DisplayName("resend면 Resend 발송기가 뜨고, smtp면 키 없이 SMTP 발송기만 뜬다")
    void choosesSender() {
        try (ConfigurableApplicationContext resend = start("resend", API_KEY);
                ConfigurableApplicationContext smtp = start("smtp", "")) {
            assertThat(resend.getBean(EmailCodeSender.class)).isInstanceOf(ResendEmailCodeSender.class);
            assertThat(smtp.getBean(EmailCodeSender.class)).isInstanceOf(SmtpEmailCodeSender.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(MailSenderAutoConfiguration.class)
    @Import({ResendEmailCodeSender.class, SmtpEmailCodeSender.class})
    static class MailOnly {

        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean
        MemberMetrics memberMetrics() {
            return new MemberMetrics(new SimpleMeterRegistry());
        }

        @Bean
        JsonMapper jsonMapper() {
            return JsonMapper.builder().build();
        }
    }

    private static ConfigurableApplicationContext start(String sender, String apiKey) {
        return new SpringApplicationBuilder(MailOnly.class)
                .web(WebApplicationType.NONE)
                .profiles("api")
                .run("--plasurf.mail.sender=" + sender, "--PLASURF_RESEND_API_KEY=" + apiKey, "--PLASURF_SMTP_HOST=localhost");
    }

    private ResendEmailCodeSender sender() {
        return sender(uri(server.getAddress().getPort()));
    }

    private ResendEmailCodeSender sender(URI endpoint) {
        return sender(endpoint, Duration.ofSeconds(5));
    }

    private ResendEmailCodeSender sender(URI endpoint, Duration timeout) {
        return new ResendEmailCodeSender(API_KEY, "no-reply@plasurf.com", timeout, metrics, json, endpoint);
    }

    private EmailCodeDelivery delivery(EmailCodeSender sender, Duration timeout) {
        return new EmailCodeDelivery(Optional.of(sender), timeout, metrics);
    }

    private static URI uri(int port) {
        return URI.create("http://127.0.0.1:" + port + "/emails");
    }

    private static URI closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return uri(socket.getLocalPort());
        }
    }

    private double limitTotal() {
        return registry.find(LIMIT_METRIC).counters().stream().mapToDouble(Counter::count).sum();
    }

    private static void await(java.util.function.BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }

    private void answer(HttpExchange exchange) throws IOException {
        try (exchange; InputStream in = exchange.getRequestBody()) {
            requests.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"), exchange.getRequestHeaders().getFirst("Content-Type"),
                    exchange.getRequestHeaders().getFirst("User-Agent"), exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                    json.readTree(in.readAllBytes())));
            if (silent) {
                awaitRelease();
                return;
            }
            exchange.getResponseHeaders().add("Location", "/elsewhere");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        }
    }

    private void awaitRelease() {
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private record Received(String method, String path, String authorization, String contentType, String userAgent,
            String idempotencyKey, JsonNode body) {
    }

    private record Incomplete(int status, boolean disconnect, EmailSendResult expected) {
    }

    /** 본문을 다 보내지 않는 서버. status가 0이면 헤더도 보내지 않는다. */
    private static final class RawServer implements AutoCloseable {

        final CountDownLatch received = new CountDownLatch(1);
        final CountDownLatch clientClosed = new CountDownLatch(1);
        private final ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        private final List<Socket> clients = new ArrayList<>();

        RawServer(int status, String partialBody, boolean disconnect) throws IOException {
            Thread.ofVirtual().start(() -> {
                try (Socket client = socket.accept()) {
                    synchronized (clients) {
                        clients.add(client);
                    }
                    client.getInputStream().read(new byte[64 * 1024]);
                    if (status != 0) {
                        client.getOutputStream().write(("HTTP/1.1 " + status + " X\r\nContent-Length: 100\r\n\r\n" + partialBody)
                                .getBytes(StandardCharsets.UTF_8));
                        client.getOutputStream().flush();
                    }
                    received.countDown();
                    if (!disconnect) {
                        // 요청이 나뉘어 와도 남은 바이트를 종료로 보지 않게 연결이 끝날 때까지 읽는다.
                        try {
                            client.getInputStream().readAllBytes();
                        } finally {
                            clientClosed.countDown();
                        }
                    }
                } catch (IOException ignored) {
                    // 클라이언트가 연결을 재설정했거나 테스트가 닫았다.
                }
            });
        }

        URI uri() {
            return ResendEmailCodeSenderTest.uri(socket.getLocalPort());
        }

        @Override
        public void close() throws IOException {
            synchronized (clients) {
                for (Socket client : clients) {
                    client.close();
                }
            }
            socket.close();
        }
    }
}
