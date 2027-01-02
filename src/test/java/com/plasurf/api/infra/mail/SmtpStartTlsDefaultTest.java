package com.plasurf.api.infra.mail;

import static com.plasurf.api.infra.mail.SmtpEmailCodeSenderTest.MAILPIT;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.infra.metrics.MemberMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/** PLASURF_SMTP_STARTTLS를 주지 않은 설정. STARTTLS를 알리지 않는 Mailpit이 TLS 없는 서버 역할을 한다. */
@SpringBootTest(
        classes = SmtpEmailCodeSenderTest.MailOnly.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "plasurf.mail.sender=smtp")
@ContextConfiguration(initializers = SmtpStartTlsDefaultTest.WithoutEnvironmentVariables.class)
@ActiveProfiles("api")
@DisplayName("SMTP STARTTLS 기본값")
class SmtpStartTlsDefaultTest {

    /** .env를 읽어 둔 셸에서 테스트를 돌려도 STARTTLS 값이 없는 상태가 되게 환경 변수를 뺀다. */
    static class WithoutEnvironmentVariables implements ApplicationContextInitializer<ConfigurableApplicationContext> {

        @Override
        public void initialize(ConfigurableApplicationContext context) {
            context.getEnvironment()
                    .getPropertySources()
                    .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        }
    }

    @Autowired
    private EmailCodeSender sender;

    @Autowired
    private JavaMailSenderImpl mailSender;

    @DynamicPropertySource
    static void smtp(DynamicPropertyRegistry registry) {
        registry.add("PLASURF_SMTP_HOST", MAILPIT::getHost);
        registry.add("PLASURF_SMTP_PORT", () -> MAILPIT.getMappedPort(1025));
    }

    @Test
    @DisplayName("값이 없으면 STARTTLS를 켜고 필수로 해서, TLS 없는 서버에는 메일을 넘기지 않고 실패한다")
    void refusesPlaintextByDefault() throws IOException, InterruptedException {
        HttpClient http = HttpClient.newHttpClient();
        URI messages = URI.create("http://" + MAILPIT.getHost() + ":" + MAILPIT.getMappedPort(8025) + "/api/v1/messages");
        http.send(HttpRequest.newBuilder(messages).DELETE().build(), HttpResponse.BodyHandlers.discarding());

        EmailSendResult result = new EmailCodeDelivery(Optional.of(sender), Duration.ofSeconds(10),
                new MemberMetrics(new SimpleMeterRegistry()))
                .deliver("user@example.com", "123456");

        assertThat(mailSender.getJavaMailProperties())
                .containsEntry("mail.smtp.starttls.enable", "true")
                .containsEntry("mail.smtp.starttls.required", "true");
        assertThat(result).isEqualTo(EmailSendResult.FAILED);
        String mailbox = http.send(HttpRequest.newBuilder(messages).GET().build(), HttpResponse.BodyHandlers.ofString())
                .body();
        assertThat(JsonMapper.builder().build().readTree(mailbox).get("messages").size())
                .isZero();
    }
}
