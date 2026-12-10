package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * 메일 발송기를 고르지 않은 설정(운영에서 SES 연동 전)에서는 메일 없이 성공하지 않고 503이어야 한다.
 * 리뷰 지적(PR #20): 가짜 발송기가 운영에서도 떠서 메일 없이 201을 돌려줄 수 있었다.
 * 기준: plasurf-docs design/api/README.md "이메일 코드 오류" (발송 실패 → 503 EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE)
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "plasurf.allowed-origins=" + SignupEmailChallengeWithoutSenderTest.ORIGIN,
            // 테스트 설정(config/application.yml)의 가짜 선택을 지운다.
            "plasurf.mail.sender="
        })
@Import(PostgresTestDatabase.class)
@DisplayName("메일 발송기가 없는 가입 인증 코드 발송")
class SignupEmailChallengeWithoutSenderTest {

    static final String ORIGIN = "http://web.test";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    @AfterEach
    void clear() {
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM signup_sessions");
    }

    @Test
    @DisplayName("503 EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE이고 행은 FAILED다")
    void failsWithoutSender() throws Exception {
        RandomToken token = RandomToken.generate();
        Instant now = Instant.now();
        jdbc.update("INSERT INTO signup_sessions (id, session_token_hash, created_at, expires_at) VALUES (uuidv7(), ?, ?, ?)",
                token.hash(), Timestamp.from(now), Timestamp.from(now.plus(Duration.ofMinutes(30))));

        HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                                + "/api/v1/signup-sessions/current/email-challenges"))
                        .header("Origin", ORIGIN)
                        .header("Cookie", SignupSessionController.COOKIE_NAME + "=" + token.value())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"a@example.com\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(res.statusCode()).isEqualTo(503);
        assertThat(json.readTree(res.body()).get("code").asString()).isEqualTo("EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT send_status FROM email_verifications", String.class)).isEqualTo("FAILED");
    }
}
