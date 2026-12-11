package com.plasurf.api.infra.mail;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * DB 없이 메일 설정과 발송기만 띄운다. 접속 설정은 application-api.yml을 거쳐 .env와 같은 이름의 값으로 준다.
 *
 * 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 3 (접수와 실패를 나눈다)
 */
@SpringBootTest(
        classes = SmtpEmailCodeSenderTest.MailOnly.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "plasurf.mail.sender=smtp")
@ActiveProfiles("api")
@DisplayName("SMTP 인증 코드 발송")
class SmtpEmailCodeSenderTest {

    /** docker-compose.yml의 mailpit과 같은 이미지다. 바꿀 때 같이 바꾼다 (REVIEW.md R-12). */
    private static final DockerImageName IMAGE = DockerImageName.parse(
            "axllent/mailpit:v1.34.1@sha256:1c0beb8db617aa61841cfcbb166529a6c246f606059038e3b0bf08d609fbfb3d");

    private static final GenericContainer<?> MAILPIT = startMailpit();

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @Autowired
    private EmailCodeSender sender;

    @Autowired
    private JavaMailSenderImpl mailSender;

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(MailSenderAutoConfiguration.class)
    @Import(SmtpEmailCodeSender.class)
    static class MailOnly {}

    @DynamicPropertySource
    static void smtp(DynamicPropertyRegistry registry) {
        registry.add("PLASURF_SMTP_HOST", MAILPIT::getHost);
        registry.add("PLASURF_SMTP_PORT", () -> MAILPIT.getMappedPort(1025));
        registry.add("PLASURF_SMTP_STARTTLS", () -> false);
    }

    @BeforeEach
    void emptyMailbox() throws IOException, InterruptedException {
        call(HttpRequest.newBuilder(api("/api/v1/messages")).DELETE());
    }

    @Test
    @DisplayName("서버가 받으면 접수로 답하고, 받는 주소와 발신 주소, 제목, 본문의 코드가 담긴다. 제목에는 코드가 없다")
    void sendsCodeMail() throws IOException, InterruptedException {
        EmailSendResult result = sender.send("user@example.com", "123456");

        assertThat(result).isEqualTo(EmailSendResult.ACCEPTED);
        JsonNode messages = get("/api/v1/messages").get("messages");
        assertThat(messages.size()).isEqualTo(1);
        JsonNode summary = messages.get(0);
        assertThat(summary.get("To").get(0).get("Address").asString()).isEqualTo("user@example.com");
        assertThat(summary.get("From").get("Address").asString()).isEqualTo("no-reply@plasurf.com");
        assertThat(summary.get("Subject").asString()).isEqualTo("[Plasurf] 이메일 인증 코드");
        JsonNode message = get("/api/v1/message/" + summary.get("ID").asString());
        assertThat(message.get("Text").asString().strip())
                .isEqualTo("Plasurf 인증 코드는 123456 입니다. 10분 동안 사용할 수 있어요. 요청하지 않았다면 이 메일을 무시해 주세요.");
    }

    @Test
    @DisplayName("서버가 없으면 발송 결과가 실패다")
    void failsWithoutServer() throws IOException {
        JavaMailSenderImpl unreachable = new JavaMailSenderImpl();
        unreachable.setHost("localhost");
        unreachable.setPort(closedPort());
        EmailCodeDelivery delivery = new EmailCodeDelivery(
                Optional.of(new SmtpEmailCodeSender(unreachable, "no-reply@plasurf.com")), Duration.ofSeconds(10));

        EmailSendResult result = delivery.deliver("user@example.com", "123456");

        assertThat(result).isEqualTo(EmailSendResult.FAILED);
    }

    @Test
    @DisplayName("설정 파일의 시간 제한 5초와 STARTTLS, 디버그 로그 끔이 발송기에 들어간다")
    void appliesSettings() {
        assertThat(mailSender.getJavaMailProperties())
                .containsEntry("mail.smtp.connectiontimeout", "5000")
                .containsEntry("mail.smtp.timeout", "5000")
                .containsEntry("mail.smtp.writetimeout", "5000")
                .containsEntry("mail.smtp.starttls.enable", "false")
                .containsEntry("mail.smtp.starttls.required", "false")
                .containsEntry("mail.debug", "false");
    }

    @Test
    @DisplayName("사용자명이 비어 있으면 비밀번호가 있어도 인증에 쓰지 않는다")
    void dropsPasswordWithoutUsername() {
        JavaMailSenderImpl smtp = new JavaMailSenderImpl();
        smtp.setUsername("");
        smtp.setPassword("leftover");

        new SmtpEmailCodeSender(smtp, "no-reply@plasurf.com");

        assertThat(smtp.getPassword()).isNull();
    }

    private static GenericContainer<?> startMailpit() {
        GenericContainer<?> container = new GenericContainer<>(IMAGE)
                .withExposedPorts(1025, 8025)
                .waitingFor(Wait.forHttp("/readyz").forPort(8025));
        // 끝나면 Testcontainers가 지운다(PostgresTestDatabase와 같다).
        container.start();
        return container;
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private URI api(String path) {
        return URI.create("http://" + MAILPIT.getHost() + ":" + MAILPIT.getMappedPort(8025) + path);
    }

    private JsonNode get(String path) throws IOException, InterruptedException {
        return json.readTree(call(HttpRequest.newBuilder(api(path)).GET()));
    }

    private String call(HttpRequest.Builder request) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }
}
