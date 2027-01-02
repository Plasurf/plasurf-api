package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.plasurf.api.auth.dto.CreatedAccount;
import com.plasurf.api.auth.entity.ConsentDocumentVersion.Key;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorResponse.FieldError;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.support.ConsentDocumentFixtures;
import com.plasurf.api.support.HeldLock;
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
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
 * 가입 완료(이메일, 소셜)의 계정 생성과 확인 소비를 실제 DB로 확인한다. HTTP(쿠키, 출처, 응답 형식)는 엔드포인트를 연결할 때 확인한다.
 * 기준: plasurf-docs design/api/authentication.md "가입 완료", "가입 완료 조건", design/authentication.md "회원 가입과 동의",
 *       "비밀번호 설정과 재설정", design/api/README.md "비밀번호와 사용자명 오류", design/data-model.md accounts, profiles,
 *       account_consents, password_credentials, oauth_identities,
 *       signup_sessions, policies/product-policy.md "프로필 정보"(새 프로필은 공개, 닉네임 최대 20자)
 */
@SpringBootTest
@Import({PostgresTestDatabase.class, SignupCompletionServiceTest.TestBeans.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("가입 완료 서비스")
class SignupCompletionServiceTest {

    static final Instant NOW = Instant.parse("2026-12-10T03:00:00Z");
    private static final String EMAIL = "surfer@example.com";
    private static final String PASSWORD = "correct horse battery";
    private static final String SUBJECT = "kakao-subject-7f3a91";
    private static final Key TERMS = new Key("termsOfService", "2026-12-01");
    private static final Key PRIVACY = new Key("privacy", "2026-11-01");
    /** 시행 중이지만 가입 필수가 아니다. */
    private static final Key LOCATION = new Key("locationInformation", "2026-11-01");
    private static final List<Key> CURRENT = List.of(TERMS, PRIVACY);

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
        insertCurrentDocuments();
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
                String.class, created.accountId())).containsExactly("privacy:2026-11-01", "termsOfService:2026-12-01");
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

        /** 근거: design/api/authentication.md "가입 완료" (누락, 중복, 추가 코드, 달라진 버전) */
        @Test
        @DisplayName("동의가 누락, 중복, 추가 코드, 다른 버전이면 SIGNUP_CONSENTS_CHANGED이고 계정 없이 가입 세션이 남는다")
        void consentsChanged() {
            String token = insertVerifiedSession(EMAIL);
            Map<String, List<Key>> submissions = Map.of(
                    "누락", List.of(TERMS),
                    "다른 버전", List.of(new Key("termsOfService", "2026-11-01"), PRIVACY),
                    "위치정보 추가", List.of(TERMS, PRIVACY, LOCATION),
                    "모르는 코드 추가", List.of(TERMS, PRIVACY, new Key("marketing", "2026-11-01")),
                    "중복 추가", List.of(TERMS, TERMS, PRIVACY),
                    "개수는 같은 중복", List.of(TERMS, TERMS));

            submissions.forEach((name, consents) -> assertThat(catchThrowableOfType(ApiException.class,
                    () -> service.complete(token, "surfer", null, PASSWORD, consents)))
                    .as(name).isNotNull().extracting(ApiException::code).isEqualTo("SIGNUP_CONSENTS_CHANGED"));

            assertThat(count("accounts")).isZero();
            assertThat(jdbc.queryForObject("SELECT consumed_at FROM signup_sessions", Timestamp.class)).isNull();
        }

        @Test
        @DisplayName("동의의 배열 순서는 비교하지 않는다")
        void consentOrderIsIgnored() {
            service.complete(insertVerifiedSession(EMAIL), "surfer", null, PASSWORD, List.of(PRIVACY, TERMS));

            assertThat(count("account_consents")).isEqualTo(2);
        }
    }

    /** 근거: design/api/authentication.md "가입 완료 조건", design/data-model.md "동의 문서 종류" */
    @Nested
    @DisplayName("필수 동의 문서")
    class RequiredDocuments {

        @Test
        @DisplayName("문서가 하나도 없으면 SERVICE_UNAVAILABLE이고 아무것도 만들거나 소비하지 않으며 문서를 넣으면 같은 가입 세션으로 가입한다")
        void noDocuments() {
            String token = insertVerifiedSession(EMAIL);
            owner.update("DELETE FROM consent_document_versions");

            assertRejected(() -> service.complete(token, "surfer", null, PASSWORD, List.of()), "SERVICE_UNAVAILABLE");

            assertNothingCreated();
            insertCurrentDocuments();
            service.complete(token, "surfer", null, PASSWORD, CURRENT);
            assertThat(count("accounts")).isEqualTo(1);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"termsOfService", "privacy"})
        @DisplayName("한 종류라도 없으면 SERVICE_UNAVAILABLE이고 빠진 코드를 ERROR로 남긴다")
        void oneMissing(String code, CapturedOutput output) {
            String token = insertVerifiedSession(EMAIL);
            owner.update("DELETE FROM consent_document_versions WHERE consent_code = ?", code);
            LogCheck logs = LogCheck.fromNow(output);

            assertRejected(() -> service.complete(token, "surfer", null, PASSWORD,
                    CURRENT.stream().filter(key -> !key.consentCode().equals(code)).toList()),
                    "SERVICE_UNAVAILABLE");

            assertNothingCreated();
            logs.hasLine("ERROR", "필수 동의 문서", code).lacks("이메일", EMAIL);
            owner.update("DELETE FROM consent_document_versions");
            insertCurrentDocuments();
            service.complete(token, "surfer", null, PASSWORD, CURRENT);
            assertThat(count("accounts")).isEqualTo(1);
        }

        @Test
        @DisplayName("한 종류가 아직 적용 전이면 SERVICE_UNAVAILABLE이고 적용 시각이 되면 가입한다")
        void notYetEffective() {
            String token = insertVerifiedSession(EMAIL);
            owner.update("UPDATE consent_document_versions SET effective_at = ? WHERE consent_code = 'privacy'",
                    ts(NOW.plusNanos(1_000)));

            assertRejected(() -> service.complete(token, "surfer", null, PASSWORD, CURRENT), "SERVICE_UNAVAILABLE");

            assertNothingCreated();
            owner.update("UPDATE consent_document_versions SET effective_at = ? WHERE consent_code = 'privacy'", ts(NOW));
            service.complete(token, "surfer", null, PASSWORD, CURRENT);
            assertThat(count("accounts")).isEqualTo(1);
        }

        @Test
        @DisplayName("위치정보 이용약관이 없어도 이메일 가입과 소셜 가입이 완료되고 동의는 두 행씩 남는다")
        void completesWithoutLocationTerms() {
            owner.update("DELETE FROM consent_document_versions WHERE consent_code = 'locationInformation'");
            String social = insertVerifiedSession("social@example.com");
            jdbc.update("UPDATE signup_sessions SET provider = 'kakao', provider_subject = ? WHERE session_token_hash = ?",
                    SUBJECT, RandomToken.hashOf(social));

            service.complete(insertVerifiedSession(EMAIL), "surfer", null, PASSWORD, CURRENT);
            service.complete(social, "surfer2", null, null, CURRENT);

            assertThat(count("accounts")).isEqualTo(2);
            assertThat(count("account_consents")).isEqualTo(4);
        }

        @Test
        @DisplayName("목록에 없는 코드의 문서는 동의를 요구하지 않고 가입을 막지 않는다")
        void unknownCodeIsIgnored() {
            ConsentDocumentFixtures.insert(owner, "marketing", "2026-11-01", NOW.minus(Duration.ofDays(1)));

            service.complete(insertVerifiedSession(EMAIL), "surfer", null, PASSWORD, CURRENT);

            assertThat(count("account_consents")).isEqualTo(2);
        }

        @Test
        @DisplayName("이메일 확인이 없으면 문서가 빠져 있어도 SIGNUP_EMAIL_VERIFICATION_REQUIRED가 먼저다")
        void verificationComesFirst() {
            String token = insertVerifiedSession(EMAIL);
            jdbc.update("UPDATE email_verifications SET verified_at = NULL");
            owner.update("DELETE FROM consent_document_versions");

            assertRejected(() -> service.complete(token, "surfer", null, PASSWORD, CURRENT), "SIGNUP_EMAIL_VERIFICATION_REQUIRED");
        }

        private void assertNothingCreated() {
            for (String table : List.of("accounts", "profiles", "account_consents", "member_sessions")) {
                assertThat(count(table)).as(table).isZero();
            }
            assertThat(jdbc.queryForObject("SELECT consumed_at FROM signup_sessions", Timestamp.class)).isNull();
            assertThat(jdbc.queryForObject("SELECT consumed_at FROM email_verifications", Timestamp.class)).isNull();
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

    /** 근거: design/api/authentication.md "가입 완료", "가입 완료 조건", design/authentication.md "회원 가입과 동의" */
    @Nested
    @DisplayName("소셜 가입")
    class Social {

        @Test
        @DisplayName("비밀번호 없이 계정을 만들고 외부 식별자를 oauth_identities로 옮기며 세션의 공급자 두 칸을 비운다")
        void completes(CapturedOutput output) {
            String token = insertSocialSession(EMAIL, SUBJECT);
            LogCheck logs = LogCheck.fromNow(output);

            CreatedAccount created = service.complete(token, "surfer", null, null, CURRENT);

            Map<String, Object> identity = jdbc.queryForMap("SELECT * FROM oauth_identities");
            assertThat(identity).containsEntry("account_id", created.accountId()).containsEntry("provider", "kakao")
                    .containsEntry("provider_subject", SUBJECT).containsEntry("linked_at", ts(NOW));
            assertThat(count("password_credentials")).isZero();
            assertThat(count("account_consents")).isEqualTo(2);
            assertThat(count("member_sessions")).isEqualTo(1);
            Map<String, Object> session = jdbc.queryForMap("SELECT * FROM signup_sessions");
            assertThat(session).containsEntry("consumed_at", ts(NOW)).containsEntry("provider", null)
                    .containsEntry("provider_subject", null);
            assertThat(jdbc.queryForObject("SELECT consumed_at FROM email_verifications", Timestamp.class)).isEqualTo(ts(NOW));
            logs.lacks("외부 식별자", SUBJECT).lacks("이메일", EMAIL);
        }

        @Test
        @DisplayName("비밀번호가 빈 문자열이어도 값이 온 것이라 VALIDATION_FAILED이고, 입력 검사의 맨 앞이다")
        void rejectsPassword() {
            String token = insertSocialSession(EMAIL, SUBJECT);

            for (String password : List.of(PASSWORD, "")) {
                assertThat(assertRejected(() -> service.complete(token, "Admin", null, password, CURRENT), "VALIDATION_FAILED")
                        .fieldErrors()).isNull();
            }

            assertUntouched(token);
        }

        @Test
        @DisplayName("이메일 가입은 비밀번호가 없으면 다른 입력보다 먼저 VALIDATION_FAILED이고, 빈 문자열은 PASSWORD_INVALID다")
        void emailRequiresPassword() {
            String token = insertVerifiedSession(EMAIL);

            assertThat(assertRejected(() -> service.complete(token, "Admin", null, null, CURRENT), "VALIDATION_FAILED")
                    .fieldErrors()).isNull();
            assertFieldError(() -> service.complete(token, "surfer", null, "", CURRENT), "PASSWORD_INVALID", "password", "TOO_SHORT");
            assertThat(count("accounts")).isZero();
        }

        @Test
        @DisplayName("이미 연결된 식별자면 SIGNUP_SOCIAL_IDENTITY_IN_USE이고 가입 세션, 확인 결과, 식별자가 그대로다")
        void identityInUse(CapturedOutput output) {
            UUID owner = linkToAnotherAccount("kakao", SUBJECT);
            String token = insertSocialSession(EMAIL, SUBJECT);
            LogCheck logs = LogCheck.fromNow(output);

            assertRejected(() -> service.complete(token, "surfer", null, null, CURRENT), "SIGNUP_SOCIAL_IDENTITY_IN_USE");

            assertThat(count("accounts")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT account_id FROM oauth_identities", UUID.class)).isEqualTo(owner);
            assertSocialSessionKept();
            logs.lacks("외부 식별자", SUBJECT).lacks("이메일", EMAIL);
        }

        @Test
        @DisplayName("같은 식별자 문자열이라도 공급자가 다르면 가입한다")
        void sameSubjectOfOtherProvider() {
            linkToAnotherAccount("google", SUBJECT);

            service.complete(insertSocialSession(EMAIL, SUBJECT), "surfer", null, null, CURRENT);

            assertThat(count("oauth_identities")).isEqualTo(2);
        }

        @Test
        @DisplayName("식별자 충돌은 입력 형식 400 뒤, 확인 결과 409, 동의 503, 사용자명과 이메일 409보다 먼저다")
        void conflictOrder() {
            linkToAnotherAccount("kakao", SUBJECT);
            String token = insertSocialSession(EMAIL, SUBJECT);
            insertAccountWithProfile(EMAIL, "taken");
            jdbc.update("UPDATE email_verifications SET verified_at = NULL");
            owner.update("DELETE FROM consent_document_versions");

            assertRejected(() -> service.complete(token, "surfer", null, PASSWORD, CURRENT), "VALIDATION_FAILED");
            assertRejected(() -> service.complete(token, "Admin", null, null, CURRENT), "USERNAME_INVALID");
            assertRejected(() -> service.complete(token, "surfer", "가".repeat(21), null, CURRENT), "VALIDATION_FAILED");
            assertRejected(() -> service.complete(token, "taken", null, null, CURRENT), "SIGNUP_SOCIAL_IDENTITY_IN_USE");
        }

        @Test
        @DisplayName("소셜 가입에도 이메일 확인이 필요하다")
        void requiresEmailVerification() {
            String token = insertSocialSession(EMAIL, SUBJECT);
            jdbc.update("UPDATE email_verifications SET verified_at = NULL");

            assertRejected(() -> service.complete(token, "surfer", null, null, CURRENT), "SIGNUP_EMAIL_VERIFICATION_REQUIRED");

            assertSocialSessionKept();
        }

        /**
         * 두 요청이 모두 사전 확인을 통과한 뒤를 만든다. 회원 세션 테이블을 잠가 먼저 온 요청을 커밋 직전에 세우면,
         * 나중 요청은 앞 요청의 식별자를 보지 못하고 저장하다가 고유 인덱스에서 기다린다.
         * 사용자명도 같게 두어, 식별자를 프로필보다 먼저 저장해야 식별자 충돌로 알린다는 것도 본다.
         */
        @Test
        @DisplayName("같은 식별자로 동시에 완료하면 나중 요청은 고유 제약에서 기다렸다가 SIGNUP_SOCIAL_IDENTITY_IN_USE다")
        void concurrentSameIdentity(CapturedOutput output) throws Exception {
            String first = insertSocialSession("a@example.com", SUBJECT);
            String second = insertSocialSession("b@example.com", SUBJECT);
            LogCheck logs = LogCheck.fromNow(output);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try (HeldLock held = HeldLock.on("LOCK TABLE member_sessions IN EXCLUSIVE MODE")) {
                Future<CreatedAccount> winner = pool.submit(() -> service.complete(first, "surfer", null, null, CURRENT));
                held.awaitWaiters(1);
                Future<CreatedAccount> loser = pool.submit(() -> service.complete(second, "surfer", null, null, CURRENT));
                held.awaitWaiters(2);
                held.rollback();

                assertThat(winner.get(30, TimeUnit.SECONDS)).isNotNull();
                assertThatThrownBy(() -> loser.get(30, TimeUnit.SECONDS)).cause()
                        .isInstanceOfSatisfying(ApiException.class,
                                e -> assertThat(e.code()).isEqualTo("SIGNUP_SOCIAL_IDENTITY_IN_USE"));
            } finally {
                pool.shutdownNow();
            }

            assertThat(count("accounts")).isEqualTo(1);
            assertThat(count("profiles")).isEqualTo(1);
            assertThat(count("oauth_identities")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM signup_sessions "
                    + "WHERE consumed_at IS NULL AND provider_subject = ?", Integer.class, SUBJECT)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM email_verifications WHERE consumed_at IS NULL",
                    Integer.class)).isEqualTo(1);
            logs.lacks("외부 식별자", SUBJECT);
        }

        /** 마이그레이션이 이름을 정하지 않은 제약이라, 서비스가 기대하는 이름을 여기에 고정한다. */
        @Test
        @DisplayName("(provider, provider_subject) 고유 제약의 이름은 oauth_identities_provider_provider_subject_key다")
        void constraintName() {
            assertThat(owner.queryForObject("SELECT conname FROM pg_constraint WHERE conrelid = 'oauth_identities'::regclass "
                    + "AND contype = 'u' AND pg_get_constraintdef(oid) = 'UNIQUE (provider, provider_subject)'", String.class))
                    .isEqualTo("oauth_identities_provider_provider_subject_key");
        }

        private void assertUntouched(String token) {
            assertThat(count("accounts")).isZero();
            assertThat(count("oauth_identities")).isZero();
            assertSocialSessionKept();
        }

        private void assertSocialSessionKept() {
            assertThat(jdbc.queryForMap("SELECT * FROM signup_sessions")).containsEntry("consumed_at", null)
                    .containsEntry("provider", "kakao").containsEntry("provider_subject", SUBJECT);
            assertThat(jdbc.queryForObject("SELECT consumed_at FROM email_verifications", Timestamp.class)).isNull();
        }

        /** 다른 회원에게 연결된 외부 식별자. 값은 그 계정 ID다. */
        private UUID linkToAnotherAccount(String provider, String subject) {
            UUID accountId = insertAccountWithProfile(provider + "-owner@example.com", provider + "_owner");
            jdbc.update("INSERT INTO oauth_identities (id, account_id, provider, provider_subject, linked_at) "
                    + "VALUES (uuidv7(), ?, ?, ?, ?)", accountId, provider, subject, ts(NOW));
            return accountId;
        }

        private String insertSocialSession(String email, String subject) {
            String token = insertVerifiedSession(email);
            jdbc.update("UPDATE signup_sessions SET provider = 'kakao', provider_subject = ? WHERE session_token_hash = ?",
                    subject, RandomToken.hashOf(token));
            return token;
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

    /** 이용약관은 2026-11-01에서 2026-12-01로 개정됐다. 지금 필수인 버전은 CURRENT다. */
    private void insertCurrentDocuments() {
        ConsentDocumentFixtures.insert(owner, "termsOfService", "2026-11-01", NOW.minus(Duration.ofDays(30)));
        ConsentDocumentFixtures.insert(owner, "termsOfService", "2026-12-01", NOW.minus(Duration.ofDays(1)));
        ConsentDocumentFixtures.insert(owner, "privacy", "2026-11-01", NOW.minus(Duration.ofDays(30)));
        ConsentDocumentFixtures.insert(owner, "locationInformation", "2026-11-01", NOW.minus(Duration.ofDays(30)));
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

    private UUID insertAccountWithProfile(String email, String username) {
        UUID accountId = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                accountId, email, ts(NOW), ts(NOW), ts(NOW));
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', true, ?, 'PUBLIC', ?, ?)", UUID.randomUUID(), accountId, username, ts(NOW), ts(NOW));
        return accountId;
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
        jdbc.update("DELETE FROM oauth_identities");
        jdbc.update("DELETE FROM account_consents");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM profile_username_reservations");
        jdbc.update("DELETE FROM accounts");
        jdbc.update("DELETE FROM email_verifications");
        jdbc.update("DELETE FROM signup_sessions");
        owner.update("DELETE FROM consent_document_versions");
    }
}
