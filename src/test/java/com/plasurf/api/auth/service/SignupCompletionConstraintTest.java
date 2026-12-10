package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;

import com.plasurf.api.auth.entity.ConsentDocumentVersion.Key;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.profile.service.UsernameAvailabilityService;
import com.plasurf.api.support.PostgresTestDatabase;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 사전 확인을 통과한 뒤 다른 가입이 먼저 커밋한 경우를 재현한다. 사전 확인을 거짓으로 바꿔 DB 고유 인덱스가 막는 경로만 탄다.
 * 동시 요청으로는 어느 경로를 탔는지 보장할 수 없어서 이렇게 고정한다(PR #29 리뷰).
 * 기준: plasurf-docs design/authentication.md "회원 가입과 동의" 2 (DB 고유 제약으로 동시 가입을 막는다),
 *       design/api/authentication.md "가입 완료 조건" (이메일 중복이면 가입 세션 유지), infrastructure/operations.md "로그"(이메일 제외)
 * 마지막 단계(Access JWT 발급)에서 실패해도 앞서 쓴 행이 모두 되돌려지는지도 여기서 본다(PR #30 리뷰).
 */
@SpringBootTest
@Import({PostgresTestDatabase.class, SignupCompletionConstraintTest.TestBeans.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("이메일 가입 완료의 중간 실패")
class SignupCompletionConstraintTest {

    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String EMAIL = "surfer@example.com";
    private static final String USERNAME = "surfer";
    private static final Set<Key> CURRENT = Set.of(new Key("TERMS", "2026-12"));

    @Autowired
    SignupCompletionService service;

    @Autowired
    JdbcTemplate jdbc;

    @MockitoSpyBean
    EmailVerificationRepository emailVerificationRepository;

    @MockitoSpyBean
    UsernameAvailabilityService usernameAvailabilityService;

    @MockitoSpyBean
    AccessTokenIssuer accessTokenIssuer;

    @PersistenceContext
    EntityManager entityManager;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @BeforeEach
    void setUp() {
        clear();
        owner.update("INSERT INTO consent_document_versions (consent_code, version, title, content_key, content_hash, published_at, effective_at) "
                + "VALUES ('TERMS', '2026-12', '이용약관', 'terms/2026-12', '\\x00', ?, ?)", ts(NOW.minusSeconds(60)), ts(NOW.minusSeconds(60)));
        // 사전 확인은 늘 "비어 있음"으로 답한다. 그 사이 다른 가입이 커밋했다고 보는 것이다.
        doReturn(false).when(emailVerificationRepository).existsAccountWithEmail(any());
        doReturn(true).when(usernameAvailabilityService).isFree(any());
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("이메일 고유 인덱스 위반은 SIGNUP_EMAIL_IN_USE이고 로그에 이메일이 없으며 가입 세션과 확인 결과를 소비하지 않는다")
    void emailConstraint(CapturedOutput output) {
        insertAccountWithProfile(EMAIL, "first");
        String token = insertVerifiedSession(EMAIL);
        int logStart = output.getAll().length();

        ApiException e = catchThrowableOfType(ApiException.class,
                () -> service.complete(token, USERNAME, null, "correct horse battery", CURRENT));

        assertThat(e.code()).isEqualTo("SIGNUP_EMAIL_IN_USE");
        assertThat(output.getAll().substring(logStart)).doesNotContain(EMAIL);
        assertNothingConsumedAndOneAccount();
    }

    @Test
    @DisplayName("사용자명 고유 인덱스 위반은 USERNAME_UNAVAILABLE이고 먼저 저장한 계정도 남지 않으며 로그에 사용자명이 없다")
    void usernameConstraint(CapturedOutput output) {
        insertAccountWithProfile("first@example.com", USERNAME);
        String token = insertVerifiedSession(EMAIL);
        int logStart = output.getAll().length();

        ApiException e = catchThrowableOfType(ApiException.class,
                () -> service.complete(token, USERNAME, null, "correct horse battery", CURRENT));

        assertThat(e.code()).isEqualTo("USERNAME_UNAVAILABLE");
        assertThat(output.getAll().substring(logStart)).doesNotContain("=(" + USERNAME + ")");
        assertNothingConsumedAndOneAccount();
    }

    @Test
    @DisplayName("세션과 갱신 토큰을 쓴 뒤 Access JWT 발급이 실패하면 계정부터 갱신 토큰까지 모두 되돌리고 가입 세션과 확인 결과를 소비하지 않는다")
    void accessTokenFailureRollsBack() {
        String token = insertVerifiedSession(EMAIL);
        Map<String, Integer> writtenBeforeFailure = new HashMap<>();
        doAnswer(invocation -> {
            // 실패 직전에 정말 행이 써졌는지 같은 트랜잭션 안에서 센다. 쓰지도 않았다면 롤백을 본 것이 아니다.
            entityManager.flush();
            for (String table : WRITTEN_TABLES) {
                writtenBeforeFailure.put(table, jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class));
            }
            throw new IllegalStateException("서명 실패(테스트)");
        }).when(accessTokenIssuer).issue(any(), any(), any(), anyLong(), any(), any());

        assertThatThrownBy(() -> service.complete(token, USERNAME, null, "correct horse battery", CURRENT))
                .isInstanceOf(IllegalStateException.class);

        assertThat(writtenBeforeFailure).containsOnlyKeys(WRITTEN_TABLES).allSatisfy((table, count) -> assertThat(count).as(table).isEqualTo(1));
        for (String table : WRITTEN_TABLES) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT consumed_at FROM signup_sessions", Timestamp.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT consumed_at FROM email_verifications", Timestamp.class)).isNull();
    }

    private static final List<String> WRITTEN_TABLES = List.of(
            "accounts", "profiles", "account_consents", "password_credentials", "member_sessions", "member_refresh_tokens");

    private void assertNothingConsumedAndOneAccount() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM profiles", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM account_consents", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM password_credentials", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member_sessions", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member_refresh_tokens", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT consumed_at FROM signup_sessions", Timestamp.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT consumed_at FROM email_verifications", Timestamp.class)).isNull();
    }

    private String insertVerifiedSession(String email) {
        RandomToken token = RandomToken.generate();
        UUID sessionId = jdbc.queryForObject("INSERT INTO signup_sessions (id, session_token_hash, created_at, expires_at) "
                        + "VALUES (uuidv7(), ?, ?, ?) RETURNING id", UUID.class,
                token.hash(), ts(NOW.minus(Duration.ofMinutes(20))), ts(NOW.plus(Duration.ofMinutes(10))));
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, secret_digest, send_status, "
                        + "send_deadline_at, accepted_at, issued_at, expires_at, verified_at) "
                        + "VALUES (uuidv7(), 'SIGNUP', 'SIGNUP_SESSION', ?, ?, '\\x00', 'ACCEPTED', ?, ?, ?, ?, ?)",
                sessionId, email, ts(NOW.minus(Duration.ofMinutes(15))), ts(NOW.minus(Duration.ofMinutes(15))),
                ts(NOW.minus(Duration.ofMinutes(15))), ts(NOW.minus(Duration.ofMinutes(5))), ts(NOW.minus(Duration.ofMinutes(3))));
        return token.value();
    }

    private void insertAccountWithProfile(String email, String username) {
        UUID accountId = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                accountId, email, ts(NOW), ts(NOW), ts(NOW));
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', true, ?, 'PUBLIC', ?, ?)", UUID.randomUUID(), accountId, username, ts(NOW), ts(NOW));
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        jdbc.update("DELETE FROM member_refresh_tokens");
        jdbc.update("DELETE FROM member_sessions");
        jdbc.update("DELETE FROM password_credentials");
        jdbc.update("DELETE FROM account_consents");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM accounts");
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM signup_sessions");
        owner.update("DELETE FROM consent_document_versions");
    }
}
