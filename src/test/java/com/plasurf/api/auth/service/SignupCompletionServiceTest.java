package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.plasurf.api.auth.dto.CreatedAccount;
import com.plasurf.api.auth.entity.ConsentDocumentVersion.Key;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorResponse.FieldError;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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

/**
 * 이메일 가입 완료의 계정 생성과 확인 소비를 실제 DB로 확인한다. HTTP(쿠키, 출처, 응답 형식)는 엔드포인트를 연결할 때 확인한다.
 * 기준: plasurf-docs design/api/authentication.md "가입 완료", "가입 완료 조건", design/authentication.md "회원 가입과 동의",
 *       "비밀번호 설정과 재설정", design/api/README.md "비밀번호와 사용자명 오류", design/data-model.md accounts, profiles,
 *       account_consents, password_credentials, policies/product-policy.md "프로필 정보"(새 프로필은 공개, 닉네임 최대 20자)
 */
@SpringBootTest
@Import({PostgresTestDatabase.class, SignupCompletionServiceTest.TestBeans.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("이메일 가입 완료 서비스")
class SignupCompletionServiceTest {

    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String EMAIL = "surfer@example.com";
    private static final String PASSWORD = "correct horse battery";
    private static final Set<Key> CURRENT = Set.of(new Key("TERMS", "2026-12"), new Key("PRIVACY", "2026-11"));

    @Autowired
    SignupCompletionService service;

    @Autowired
    JdbcTemplate jdbc;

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
        // TERMS는 2026-11에서 2026-12로 개정됐다. 지금 필수인 것은 TERMS 2026-12, PRIVACY 2026-11이다.
        owner.update("INSERT INTO consent_document_versions (consent_code, version, title, content_key, content_hash, published_at, effective_at) "
                        + "VALUES ('TERMS', '2026-11', '이용약관', 'terms/2026-11', '\\x00', ?, ?), "
                        + "('TERMS', '2026-12', '이용약관', 'terms/2026-12', '\\x00', ?, ?), "
                        + "('PRIVACY', '2026-11', '개인정보 처리방침', 'privacy/2026-11', '\\x00', ?, ?)",
                ts(NOW.minus(Duration.ofDays(40))), ts(NOW.minus(Duration.ofDays(30))),
                ts(NOW.minus(Duration.ofDays(2))), ts(NOW.minus(Duration.ofDays(1))),
                ts(NOW.minus(Duration.ofDays(40))), ts(NOW.minus(Duration.ofDays(30))));
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("계정, 기본 프로필, 동의, 비밀번호를 만들고 가입 세션과 확인 결과를 소비한다")
    void completes(CapturedOutput output) {
        String token = insertVerifiedSession(EMAIL);
        LogCheck logs = LogCheck.fromNow(output);

        CreatedAccount created = service.complete(token, "Surfer_01", "  café 서퍼 ", PASSWORD, CURRENT);

        Map<String, Object> account = jdbc.queryForMap("SELECT * FROM accounts WHERE id = ?", created.accountId());
        assertThat(account).containsEntry("status", "ACTIVE").containsEntry("email", EMAIL).containsEntry("auth_version", 1L);
        assertThat(account.get("email_verified_at")).isEqualTo(ts(NOW.minus(Duration.ofMinutes(3))));
        Map<String, Object> profile = jdbc.queryForMap("SELECT * FROM profiles WHERE id = ?", created.profileId());
        assertThat(profile).containsEntry("account_id", created.accountId()).containsEntry("is_default", true)
                .containsEntry("username", "surfer_01").containsEntry("nickname", "café 서퍼")
                .containsEntry("visibility", "PUBLIC").containsEntry("status", "ACTIVE").containsEntry("content_version", 1L);
        assertThat(jdbc.queryForList("SELECT consent_code || ':' || version FROM account_consents WHERE account_id = ? ORDER BY 1",
                String.class, created.accountId())).containsExactly("PRIVACY:2026-11", "TERMS:2026-12");
        assertThat(jdbc.queryForObject("SELECT password_hash FROM password_credentials WHERE account_id = ?", String.class,
                created.accountId())).startsWith("$argon2id$v=19$m=19456,t=2,p=1$");
        assertThat(jdbc.queryForObject("SELECT consumed_at FROM signup_sessions", Timestamp.class)).isEqualTo(ts(NOW));
        assertThat(jdbc.queryForObject("SELECT consumed_at FROM email_verifications", Timestamp.class)).isEqualTo(ts(NOW));
        logs.lacks("이메일", EMAIL).lacks("정규화한 사용자명", "surfer_01").lacks("입력한 사용자명", "Surfer_01")
                .lacks("비밀번호", PASSWORD).lacks("갱신 토큰", created.login().refreshToken())
                .lacks("Access JWT", created.login().accessToken());
    }

    /** 근거: design/data-model.md member_sessions, member_refresh_tokens, design/authentication.md "회원 세션과 갱신" (유휴 7일, 최대 30일) */
    @Test
    @DisplayName("같은 트랜잭션에서 회원 세션과 활성 갱신 토큰을 만든다. 갱신 토큰은 해시만 저장하고 세션의 이른 만료에 끝난다")
    void opensMemberSession() {
        CreatedAccount created = service.complete(insertVerifiedSession(EMAIL), "surfer", null, PASSWORD, CURRENT);

        Map<String, Object> session = jdbc.queryForMap("SELECT * FROM member_sessions");
        assertThat(session).containsEntry("account_id", created.accountId())
                .containsEntry("created_at", ts(NOW)).containsEntry("last_seen_at", ts(NOW))
                .containsEntry("idle_expires_at", ts(NOW.plus(Duration.ofDays(7))))
                .containsEntry("absolute_expires_at", ts(NOW.plus(Duration.ofDays(30))));
        assertThat(session.get("revoked_at")).isNull();
        Map<String, Object> refresh = jdbc.queryForMap("SELECT * FROM member_refresh_tokens");
        assertThat(refresh).containsEntry("session_id", session.get("id")).containsEntry("status", "ACTIVE")
                .containsEntry("issued_at", ts(NOW)).containsEntry("expires_at", ts(NOW.plus(Duration.ofDays(7))));
        assertThat((byte[]) refresh.get("token_hash")).isEqualTo(RandomToken.hashOf(created.login().refreshToken()));
        assertThat(created.login().refreshExpiresAt()).isEqualTo(NOW.plus(Duration.ofDays(7)));
        assertThat(created.login().accessExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(5)));
    }

    @Test
    @DisplayName("닉네임이 공백뿐이면 NULL로 저장한다")
    void blankNicknameIsNull() {
        service.complete(insertVerifiedSession(EMAIL), "surfer", " \t ", PASSWORD, CURRENT);

        assertThat(jdbc.queryForObject("SELECT nickname FROM profiles", String.class)).isNull();
    }

    @Test
    @DisplayName("닉네임은 20자까지 받고 21자는 VALIDATION_FAILED다")
    void nicknameLength() {
        assertRejected(() -> service.complete(insertVerifiedSession(EMAIL), "surfer", "가".repeat(21), PASSWORD, CURRENT),
                "VALIDATION_FAILED");

        service.complete(insertVerifiedSession(EMAIL), "surfer", "가".repeat(20), PASSWORD, CURRENT);

        assertThat(count("accounts")).isEqualTo(1);
    }

    /** PostgreSQL text는 NUL을 저장하지 못해 거르지 않으면 500이 된다(PR #29 리뷰). */
    @Test
    @DisplayName("닉네임에 NUL(U+0000)이 있으면 VALIDATION_FAILED이고 계정을 만들지 않는다")
    void nicknameWithNul() {
        assertRejected(() -> service.complete(insertVerifiedSession(EMAIL), "surfer", "a\u0000b", PASSWORD, CURRENT),
                "VALIDATION_FAILED");
        assertThat(count("accounts")).isZero();
    }

    /**
     * 가설: 닉네임의 짝 없는 서로게이트를 거르지 않으면 DB 변환에서 ?로 바뀐 채 저장된다. 이모지(짝이 맞는 쌍)는 계속 받는다.
     * 근거: policies/product-policy.md "공통 입력 기준"
     */
    @Test
    @DisplayName("닉네임의 짝 없는 서로게이트는 VALIDATION_FAILED이고 이모지는 그대로 저장한다")
    void nicknameSurrogates() {
        String token = insertVerifiedSession(EMAIL);

        assertRejected(() -> service.complete(token, "surfer", "a\ud800b", PASSWORD, CURRENT), "VALIDATION_FAILED");
        assertThat(count("accounts")).isZero();

        service.complete(token, "surfer", "서퍼\uD83C\uDF0A", PASSWORD, CURRENT);

        assertThat(jdbc.queryForObject("SELECT nickname FROM profiles", String.class)).isEqualTo("서퍼\uD83C\uDF0A");
    }

    @Test
    @DisplayName("소비된 가입 세션으로 다시 완료하면 SIGNUP_SESSION_UNAVAILABLE이다")
    void cannotCompleteTwice() {
        String token = insertVerifiedSession(EMAIL);
        service.complete(token, "surfer", null, PASSWORD, CURRENT);

        assertRejected(() -> service.complete(token, "surfer2", null, PASSWORD, CURRENT), "SIGNUP_SESSION_UNAVAILABLE");
        assertThat(count("accounts")).isEqualTo(1);
    }

    @Nested
    @DisplayName("입력 정책")
    class Policies {

        @Test
        @DisplayName("사용자명 형식 위반은 USERNAME_INVALID와 INVALID_FORMAT, 예약어는 RESERVED다")
        void invalidUsername() {
            String token = insertVerifiedSession(EMAIL);

            assertFieldError(() -> service.complete(token, "surf..er", null, PASSWORD, CURRENT), "USERNAME_INVALID", "username", "INVALID_FORMAT");
            assertFieldError(() -> service.complete(token, "Admin", null, PASSWORD, CURRENT), "USERNAME_INVALID", "username", "RESERVED");
            assertThat(count("accounts")).isZero();
        }

        @Test
        @DisplayName("사용 중이거나 재사용 제한 중인 사용자명은 USERNAME_UNAVAILABLE이다")
        void unavailableUsername() {
            insertAccountWithProfile("other@example.com", "taken");
            jdbc.update("INSERT INTO profile_username_reservations (username, reserved_until) VALUES ('returned', ?)",
                    ts(NOW.plusSeconds(1)));
            String token = insertVerifiedSession(EMAIL);

            assertRejected(() -> service.complete(token, "TAKEN", null, PASSWORD, CURRENT), "USERNAME_UNAVAILABLE");
            assertRejected(() -> service.complete(token, "returned", null, PASSWORD, CURRENT), "USERNAME_UNAVAILABLE");
            assertThat(count("accounts")).isEqualTo(1);
        }

        @Test
        @DisplayName("비밀번호가 9자, 129자, 차단 목록이면 PASSWORD_INVALID와 TOO_SHORT, TOO_LONG, BLOCKED다")
        void invalidPassword() {
            String token = insertVerifiedSession(EMAIL);

            assertFieldError(() -> service.complete(token, "surfer", null, "a".repeat(9), CURRENT), "PASSWORD_INVALID", "password", "TOO_SHORT");
            assertFieldError(() -> service.complete(token, "surfer", null, "a".repeat(129), CURRENT), "PASSWORD_INVALID", "password", "TOO_LONG");
            assertFieldError(() -> service.complete(token, "surfer", null, "QwertyUiop", CURRENT), "PASSWORD_INVALID", "password", "BLOCKED");
            assertThat(count("accounts")).isZero();
        }

        @Test
        @DisplayName("제출한 동의가 지금 필수 문서 버전과 다르거나 빠지면 SIGNUP_CONSENTS_CHANGED다")
        void consentsChanged() {
            String token = insertVerifiedSession(EMAIL);

            assertRejected(() -> service.complete(token, "surfer", null, PASSWORD,
                    Set.of(new Key("TERMS", "2026-11"), new Key("PRIVACY", "2026-11"))), "SIGNUP_CONSENTS_CHANGED");
            assertRejected(() -> service.complete(token, "surfer", null, PASSWORD, Set.of(new Key("TERMS", "2026-12"))),
                    "SIGNUP_CONSENTS_CHANGED");
            assertThat(count("accounts")).isZero();
        }
    }

    @Nested
    @DisplayName("이메일 확인 결과")
    class Verification {

        @Test
        @DisplayName("확인하지 않은 코드뿐이면 SIGNUP_EMAIL_VERIFICATION_REQUIRED다")
        void notVerified() {
            String token = insertVerifiedSession(EMAIL);
            jdbc.update("UPDATE email_verifications SET verified_at = NULL");

            assertRejected(() -> service.complete(token, "surfer", null, PASSWORD, CURRENT), "SIGNUP_EMAIL_VERIFICATION_REQUIRED");
        }

        @Test
        @DisplayName("무효화된 확인 결과는 쓰지 않는다")
        void invalidated() {
            String token = insertVerifiedSession(EMAIL);
            jdbc.update("UPDATE email_verifications SET invalidated_at = ?", ts(NOW.minusSeconds(1)));

            assertRejected(() -> service.complete(token, "surfer", null, PASSWORD, CURRENT), "SIGNUP_EMAIL_VERIFICATION_REQUIRED");
        }

        @Test
        @DisplayName("확인 뒤 다른 가입이 이메일을 등록했으면 SIGNUP_EMAIL_IN_USE이고 가입 세션과 확인 결과는 그대로다")
        void emailTakenMeanwhile() {
            String token = insertVerifiedSession(EMAIL);
            insertAccountWithProfile(EMAIL, "first");

            assertRejected(() -> service.complete(token, "surfer", null, PASSWORD, CURRENT), "SIGNUP_EMAIL_IN_USE");
            assertThat(jdbc.queryForObject("SELECT consumed_at FROM signup_sessions", Timestamp.class)).isNull();
            assertThat(jdbc.queryForObject("SELECT consumed_at FROM email_verifications", Timestamp.class)).isNull();
            assertThat(count("member_sessions")).isZero();
            assertThat(count("member_refresh_tokens")).isZero();
        }
    }

    /** 두 요청을 동시에 보내 DB 잠금과 고유 인덱스가 계정을 하나로 막는지 본다. 근거: design/authentication.md "회원 가입과 동의" 2 */
    @Nested
    @DisplayName("동시 완료")
    class Concurrency {

        @Test
        @DisplayName("같은 가입 세션으로 동시에 두 번 완료해도 계정은 하나고 나머지는 SIGNUP_SESSION_UNAVAILABLE이다")
        void sameSession() throws Exception {
            String token = insertVerifiedSession(EMAIL);

            List<String> outcomes = race(
                    () -> service.complete(token, "surfer", null, PASSWORD, CURRENT),
                    () -> service.complete(token, "surfer2", null, PASSWORD, CURRENT));

            assertThat(outcomes).containsExactlyInAnyOrder("CREATED", "SIGNUP_SESSION_UNAVAILABLE");
            assertThat(count("accounts")).isEqualTo(1);
        }

        @Test
        @DisplayName("다른 가입 세션이 같은 사용자명으로 동시에 완료하면 하나만 만들고 나머지는 USERNAME_UNAVAILABLE이다")
        void sameUsername() throws Exception {
            String first = insertVerifiedSession("a@example.com");
            String second = insertVerifiedSession("b@example.com");

            List<String> outcomes = race(
                    () -> service.complete(first, "surfer", null, PASSWORD, CURRENT),
                    () -> service.complete(second, "SURFER", null, PASSWORD, CURRENT));

            assertThat(outcomes).containsExactlyInAnyOrder("CREATED", "USERNAME_UNAVAILABLE");
            assertThat(count("accounts")).isEqualTo(1);
            assertThat(count("profiles")).isEqualTo(1);
        }

        @Test
        @DisplayName("다른 가입 세션이 같은 이메일로 동시에 완료하면 하나만 만들고 나머지는 SIGNUP_EMAIL_IN_USE이다")
        void sameEmail() throws Exception {
            String first = insertVerifiedSession(EMAIL);
            String second = insertVerifiedSession(EMAIL);

            List<String> outcomes = race(
                    () -> service.complete(first, "surfer1", null, PASSWORD, CURRENT),
                    () -> service.complete(second, "surfer2", null, PASSWORD, CURRENT));

            assertThat(outcomes).containsExactlyInAnyOrder("CREATED", "SIGNUP_EMAIL_IN_USE");
            assertThat(count("accounts")).isEqualTo(1);
            assertThat(count("profiles")).isEqualTo(1);
        }

        /** 각 호출의 결과. 성공은 CREATED, 거절은 오류 코드 */
        @SafeVarargs
        private List<String> race(Callable<CreatedAccount>... calls) throws Exception {
            try (ExecutorService pool = Executors.newFixedThreadPool(calls.length)) {
                List<Callable<String>> outcomes = new ArrayList<>();
                for (Callable<CreatedAccount> call : calls) {
                    outcomes.add(() -> {
                        try {
                            call.call();
                            return "CREATED";
                        } catch (ApiException e) {
                            return e.code();
                        }
                    });
                }
                List<String> results = new ArrayList<>();
                for (Future<String> future : pool.invokeAll(outcomes)) {
                    results.add(future.get());
                }
                return results;
            }
        }
    }

    private static ApiException assertRejected(Runnable call, String code) {
        ApiException e = catchThrowableOfType(ApiException.class, call::run);
        assertThat(e).as("ApiException이 나야 한다").isNotNull();
        assertThat(e.code()).isEqualTo(code);
        return e;
    }

    private static void assertFieldError(Runnable call, String code, String field, String fieldCode) {
        assertThat(assertRejected(call, code).fieldErrors()).containsExactly(new FieldError(field, fieldCode));
    }

    /** 3분 전에 확인을 마친 이메일이 묶인 가입 세션. 코드는 이미 만료됐어도 확인 결과는 쓸 수 있다. 값은 가입 쿠키 토큰이다. */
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

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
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
        jdbc.update("DELETE FROM profile_username_reservations");
        jdbc.update("DELETE FROM accounts");
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM signup_sessions");
        owner.update("DELETE FROM consent_document_versions");
    }
}
