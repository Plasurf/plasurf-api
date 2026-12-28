package com.plasurf.api.infra.mail;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.infra.mail.FakeSmtpServer.Behavior;
import com.plasurf.api.infra.metrics.MemberMetrics;
import com.plasurf.api.support.LogCheck;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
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
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("SMTP 인증 코드 발송")
class SmtpEmailCodeSenderTest {

    /** docker-compose.yml의 mailpit과 같은 이미지다. 바꿀 때 같이 바꾼다 (REVIEW.md R-12). */
    private static final DockerImageName IMAGE = DockerImageName.parse(
            "axllent/mailpit:v1.34.1@sha256:1c0beb8db617aa61841cfcbb166529a6c246f606059038e3b0bf08d609fbfb3d");

    static final GenericContainer<?> MAILPIT = startMailpit();

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @Autowired
    private EmailCodeSender sender;

    @Autowired
    private JavaMailSenderImpl mailSender;

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(MailSenderAutoConfiguration.class)
    @Import(SmtpEmailCodeSender.class)
    static class MailOnly {

        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }
    }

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
    @DisplayName("프로필 삭제 코드는 제목과 본문에 어떤 동작의 코드인지 적고, 제목에는 코드가 없다")
    void sendsProfileDeletionMail() throws IOException, InterruptedException {
        EmailSendResult result = sender.send(EmailCodePurpose.PROFILE_DELETE, "user@example.com", "123456");

        assertThat(result).isEqualTo(EmailSendResult.ACCEPTED);
        JsonNode summary = get("/api/v1/messages").get("messages").get(0);
        assertThat(summary.get("Subject").asString()).isEqualTo("[Plasurf] 프로필 삭제 인증 코드");
        JsonNode message = get("/api/v1/message/" + summary.get("ID").asString());
        assertThat(message.get("Text").asString().strip()).isEqualTo("Plasurf 프로필 삭제 인증 코드는 123456 입니다. 10분 동안 사용할 수 있어요. "
                + "요청하지 않았다면 이 메일을 무시하고, 코드를 다른 사람에게 알려 주지 마세요.");
    }

    @Test
    @DisplayName("계정 탈퇴 코드는 제목과 본문에 어떤 동작의 코드인지 적고, 제목에는 코드가 없다")
    void sendsWithdrawalMail() throws IOException, InterruptedException {
        EmailSendResult result = sender.send(EmailCodePurpose.WITHDRAWAL_REQUEST, "user@example.com", "123456");

        assertThat(result).isEqualTo(EmailSendResult.ACCEPTED);
        JsonNode summary = get("/api/v1/messages").get("messages").get(0);
        assertThat(summary.get("Subject").asString()).isEqualTo("[Plasurf] 계정 탈퇴 인증 코드");
        JsonNode message = get("/api/v1/message/" + summary.get("ID").asString());
        assertThat(message.get("Text").asString().strip()).isEqualTo("Plasurf 계정 탈퇴 인증 코드는 123456 입니다. 10분 동안 사용할 수 있어요. "
                + "요청하지 않았다면 이 메일을 무시하고, 코드를 다른 사람에게 알려 주지 마세요.");
    }

    @Test
    @DisplayName("재설정 링크는 제목에 링크 없이, 본문에 링크 한 줄과 최대 30분 안내를 적는다")
    void sendsPasswordResetMail() throws IOException, InterruptedException {
        String link = "https://plasurf.com/password/reset#token=" + "a".repeat(64);

        EmailSendResult result = sender.send(EmailCodePurpose.PASSWORD_RESET, "user@example.com", link);

        assertThat(result).isEqualTo(EmailSendResult.ACCEPTED);
        JsonNode summary = get("/api/v1/messages").get("messages").get(0);
        assertThat(summary.get("Subject").asString()).isEqualTo("[Plasurf] 비밀번호 설정 링크");
        JsonNode message = get("/api/v1/message/" + summary.get("ID").asString());
        assertThat(message.get("Text").asString().strip().lines()).containsExactly(
                "아래 링크에서 Plasurf 비밀번호를 설정해 주세요. 링크는 최대 30분 동안 사용할 수 있어요.", "", link, "",
                "요청하지 않았다면 이 메일을 무시해 주세요.");
    }

    @Test
    @DisplayName("서버가 없으면 발송 결과가 실패다")
    void failsWithoutServer() throws IOException {
        EmailCodeDelivery delivery = delivery(smtpTo(closedPort()));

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
                .containsEntry("mail.smtp.ssl.checkserveridentity", "true")
                .containsEntry("mail.smtp.quitwait", "false")
                .containsEntry("mail.debug", "false");
    }

    @Test
    @DisplayName("보내는 주소의 응답 전에 연결이 끊기면 본문을 넘기지 않았으므로 실패다")
    void failsWhenDisconnectedAtSender() throws IOException {
        assertThat(deliverTo(Behavior.DISCONNECT_AT_MAIL)).isEqualTo(EmailSendResult.FAILED);
    }

    @Test
    @DisplayName("받는 주소의 응답 전에 연결이 끊기면 본문을 넘기지 않았으므로 실패다")
    void failsWhenDisconnectedAtRecipient() throws IOException {
        assertThat(deliverTo(Behavior.DISCONNECT_AT_RECIPIENT)).isEqualTo(EmailSendResult.FAILED);
    }

    @Test
    @DisplayName("본문 전송 허락(354) 전에 연결이 끊기면 실패다")
    void failsWhenDisconnectedBeforeBody() throws IOException {
        assertThat(deliverTo(Behavior.DISCONNECT_AT_DATA)).isEqualTo(EmailSendResult.FAILED);
    }

    @Test
    @DisplayName("본문을 보낸 뒤 접수 응답 없이 연결이 끊기면 접수 미확인이다")
    void unconfirmedWhenDisconnectedBeforeReply() throws IOException {
        assertThat(deliverTo(Behavior.DISCONNECT_AFTER_DATA)).isEqualTo(EmailSendResult.UNCONFIRMED);
    }

    @Test
    @DisplayName("본문을 보낸 뒤 접수 응답이 SMTP 읽기 시간 제한까지 오지 않으면 접수 미확인이다")
    void unconfirmedWhenReplyTimesOut() throws IOException {
        assertThat(deliverTo(Behavior.SILENT_AFTER_DATA)).isEqualTo(EmailSendResult.UNCONFIRMED);
    }

    @Test
    @DisplayName("접수 응답을 받은 뒤 연결이 끊겨도 접수다")
    void acceptedWhenDisconnectedAfterReply() throws IOException {
        assertThat(deliverTo(Behavior.ACCEPT_THEN_DISCONNECT)).isEqualTo(EmailSendResult.ACCEPTED);
    }

    @Test
    @DisplayName("접수 응답 뒤 서버가 QUIT에 답하지 않아도 기다리지 않고 접수다")
    void acceptedWithoutWaitingForQuitReply() throws IOException {
        try (FakeSmtpServer server = new FakeSmtpServer(Behavior.ACCEPT_THEN_IGNORE_QUIT)) {
            // 설정 파일의 값을 그대로 쓴다(SMTP 읽기 제한 5초). 발송 대기는 그보다 짧은 2초로 둔다.
            JavaMailSenderImpl smtp = new JavaMailSenderImpl();
            smtp.setHost("localhost");
            smtp.setPort(server.port());
            smtp.setJavaMailProperties(mailSender.getJavaMailProperties());
            EmailCodeDelivery delivery = new EmailCodeDelivery(Optional.of(sender(smtp)), Duration.ofSeconds(2),
                    new MemberMetrics(new SimpleMeterRegistry()));

            EmailSendResult result = delivery.deliver("user@example.com", "123456");

            assertThat(result).isEqualTo(EmailSendResult.ACCEPTED);
        }
    }

    @Test
    @DisplayName("서버가 본문을 오류 코드로 거절하면 실패다")
    void failsWhenDataRejected() throws IOException {
        assertThat(deliverTo(Behavior.REJECT_AFTER_DATA)).isEqualTo(EmailSendResult.FAILED);
    }

    @Test
    @DisplayName("서버가 받는 주소를 오류 코드로 거절하면 실패다")
    void failsWhenRecipientRejected() throws IOException {
        assertThat(deliverTo(Behavior.REJECT_RECIPIENT)).isEqualTo(EmailSendResult.FAILED);
    }

    @Test
    @DisplayName("사용자명이 비어 있으면 비밀번호가 있어도 인증하지 않는다")
    void skipsAuthWithoutUsername() throws IOException {
        try (FakeSmtpServer server = new FakeSmtpServer(Behavior.ACCEPT_THEN_DISCONNECT)) {
            JavaMailSenderImpl smtp = smtpTo(server.port());
            smtp.setUsername("");
            smtp.setPassword("leftover");

            sender(smtp).send("user@example.com", "123456");

            assertThat(server.commands()).anyMatch(line -> line.startsWith("EHLO"));
            assertThat(server.commands()).noneMatch(line -> line.startsWith("AUTH"));
        }
    }

    /**
     * Angus Mail은 java.util.logging으로 SMTP 대화와 주소를 남긴다. 상위 로거를 TRACE로 올려도 설정 파일의 OFF가 남는지 본다.
     * 근거: plasurf-docs infrastructure/operations.md "로그"
     */
    @Test
    @DisplayName("상위 로그 수준을 TRACE로 올려도 발송 로그에 받는 주소와 코드가 남지 않는다")
    void keepsAddressAndCodeOutOfLogs(CapturedOutput output) {
        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        logging.setLogLevel("org.eclipse", LogLevel.TRACE);
        try {
            // 상위 로거를 올린 것이 실제 출력까지 닿는지 먼저 확인한다.
            java.util.logging.Logger.getLogger("org.eclipse.probe").finest("probe-line");

            sender.send("secret-address@example.com", "987654");
        } finally {
            logging.setLogLevel("org.eclipse", null);
        }

        LogCheck.all(output)
                .has("probe-line")
                .lacks("이메일", "secret-address@example.com")
                .lacks("코드", "987654");
    }

    private EmailSendResult deliverTo(Behavior behavior) throws IOException {
        try (FakeSmtpServer server = new FakeSmtpServer(behavior)) {
            return delivery(smtpTo(server.port())).deliver("user@example.com", "123456");
        }
    }

    /**
     * 발송 대기 제한(10초)보다 SMTP 읽기 제한(3초)을 짧게 둬 발송기의 판정을 본다.
     *
     * 주의: 더 줄이지 않는다. 0.5초로 두면 본문을 보내기 전의 응답이 그보다 늦을 때 접수 미확인이 실패로 나온다(2026-12-27, #143).
     */
    private static JavaMailSenderImpl smtpTo(int port) {
        JavaMailSenderImpl smtp = new JavaMailSenderImpl();
        smtp.setHost("localhost");
        smtp.setPort(port);
        smtp.getJavaMailProperties().put("mail.smtp.timeout", "3000");
        return smtp;
    }

    private static EmailCodeDelivery delivery(JavaMailSenderImpl smtp) {
        return new EmailCodeDelivery(Optional.of(sender(smtp)), Duration.ofSeconds(10),
                    new MemberMetrics(new SimpleMeterRegistry()));
    }

    private static SmtpEmailCodeSender sender(JavaMailSenderImpl smtp) {
        return new SmtpEmailCodeSender(smtp, "no-reply@plasurf.com", Clock.systemUTC());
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
