package com.plasurf.api.auth.controller;

import static com.plasurf.api.social.controller.SocialFixture.ts;
import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.auth.entity.VerificationCode;
import com.plasurf.api.auth.service.EmailCodeDigester;
import com.plasurf.api.auth.service.MemberSessionService;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 프로필 삭제를 실제 서버와 DB로 확인한다.
 * 기준: plasurf-docs design/api/openapi/member/profiles.yaml confirmProfileDeletion, design/api/profiles.md "프로필 삭제",
 *       design/data-lifecycle.md "프로필 삭제", design/api/README.md "이메일 코드 오류", design/data-model.md media(잠금 순서)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("프로필 삭제")
class ProfileDeletionTest {

    private static final String CODE = "135790";
    private static final String WRONG = "024681";

    /**
     * 지워지는 테이블과, 그 행이 프로필 ?에 속하는지 보는 조건. 지운 뒤 남은 행이 지우기 전의 "속하지 않는 행"과 똑같은지 비교한다.
     * 그래서 덜 지운 것과 더 지운 것을 모두 잡는다. 관계는 두 방향이라 ?가 두 번 나온다.
     */
    private static final Map<String, String> CLEANED = new LinkedHashMap<>();

    static {
        CLEANED.put("profile_place_photos", "profile_place_id IN (SELECT id FROM profile_places WHERE profile_id = ?)");
        CLEANED.put("profile_places", "profile_id = ?");
        CLEANED.put("post_photos", "post_id IN (SELECT id FROM posts WHERE author_profile_id = ?)");
        CLEANED.put("posts", "author_profile_id = ?");
        CLEANED.put("post_creation_keys", "profile_id = ?");
        CLEANED.put("follows", "? IN (follower_profile_id, followed_profile_id)");
        CLEANED.put("follow_requests", "? IN (requester_profile_id, target_profile_id)");
        CLEANED.put("profile_blocks", "? IN (blocker_profile_id, blocked_profile_id)");
        CLEANED.put("notifications", "? IN (recipient_profile_id, actor_profile_id)");
    }

    private static final List<String> KEPT = List.of("reports", "report_snapshots");

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    EmailCodeDigester digester;

    @Autowired
    MemberSessionService memberSessionService;

    @Autowired
    FixedTestClock.Adjustable clock;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private SocialFixture f;
    private PlaceFixture p;
    private UUID account;
    /** 토큰의 프로필이자 기본 프로필 */
    private UUID me;
    /** 지우려는 같은 계정의 다른 프로필 */
    private UUID target;
    /** 다른 계정의 프로필 */
    private UUID other;
    private UUID session;
    private UUID challenge;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        p = new PlaceFixture(jdbc);
        clear();
        account = f.account("ACTIVE");
        me = f.profile(account, "PUBLIC");
        target = f.profile(account, "PUBLIC");
        other = f.member();
        session = session(account);
        challenge = challenge(target, session);
    }

    @AfterEach
    void clear() {
        owner.execute("ALTER TABLE media_deletion_jobs DROP CONSTRAINT IF EXISTS test_failure");
        jdbc.update("DELETE FROM email_verifications");
        owner.update("DELETE FROM reports");
        owner.update("DELETE FROM report_snapshots");
        owner.update("DELETE FROM profile_username_reservations");
        p.clear(f);
        clock.reset();
    }

    @Nested
    @DisplayName("성공하면 204이고")
    class Deleted {

        @Test
        @DisplayName("콘텐츠, 관계, 알림은 지운 프로필의 것만 모두 사라지고, 신고는 그대로며 노출 제한 기록은 남고 지운 프로필의 것만 끝난다")
        void cleansOnlyTarget() throws Exception {
            fillAll();
            Map<String, List<String>> unrelated = new LinkedHashMap<>();
            CLEANED.forEach((table, belongs) -> {
                unrelated.put(table, rows(table, "NOT (" + belongs + ")", target));
                assertThat(unrelated.get(table)).as("남아야 할 행이 준비됐다: " + table).isNotEmpty();
                assertThat(rows(table, belongs, target)).as("지울 행이 준비됐다: " + table).isNotEmpty();
            });
            Map<String, List<String>> kept = snapshot(KEPT);
            List<UUID> ending = activeRestrictions(target);
            List<String> otherRestrictions = restrictionsExcept(ending);
            assertThat(ending).isNotEmpty();

            deleted(delete(target, challenge, CODE, null));

            CLEANED.keySet().forEach(table -> assertThat(rows(table, "true")).as(table).isEqualTo(unrelated.get(table)));
            assertThat(snapshot(KEPT)).isEqualTo(kept);
            assertEndedOnly(ending, otherRestrictions);
        }

        @Test
        @DisplayName("지운 프로필과 그 글, 대표 리뷰의 진행 중인 제한을 모두 끝내고, 남의 제한과 이미 끝난 제한은 그대로다")
        void endsRestrictions() throws Exception {
            fillAll();
            for (UUID profile : List.of(target, me, other)) {
                p.restrictPost(jdbc.queryForObject("SELECT id FROM posts WHERE author_profile_id = ?", UUID.class, profile), profile, null);
                p.restrictReview(jdbc.queryForObject("SELECT review_id FROM profile_places WHERE profile_id = ?", UUID.class, profile), profile);
            }
            f.restrict(target, NOW.minus(Duration.ofDays(1)));
            p.restrictPost(UUID.randomUUID(), target, NOW.minus(Duration.ofDays(1)));
            List<UUID> ending = activeRestrictions(target);
            List<String> others = restrictionsExcept(ending);
            assertThat(ending).as("프로필, 게시글, 대표 리뷰").hasSize(3);

            deleted(delete(target, challenge, CODE, null));

            assertEndedOnly(ending, others);
        }

        @Test
        @DisplayName("행과 content_version은 남기고 개인정보를 비우며, 다른 프로필은 그대로고 사용자명을 30일 예약한다")
        void clearsProfile() throws Exception {
            fillAll();
            jdbc.update("UPDATE profiles SET bio = '소개', content_version = 7");
            List<String> others = rows("profiles", "id <> ?", target);
            clock.set(NOW.plusSeconds(60));

            deleted(delete(target, challenge, CODE, null));

            assertThat(jdbc.queryForMap("SELECT * FROM profiles WHERE id = ?", target))
                    .containsEntry("account_id", account).containsEntry("status", "DELETED").containsEntry("is_default", false)
                    .containsEntry("username", null).containsEntry("nickname", null).containsEntry("bio", null)
                    .containsEntry("photo_media_id", null).containsEntry("visibility", null).containsEntry("content_version", 7L)
                    .containsEntry("created_at", ts(NOW)).containsEntry("deleted_at", ts(clock.instant()))
                    .containsEntry("updated_at", ts(clock.instant()));
            assertThat(rows("profiles", "id <> ?", target)).isEqualTo(others);
            assertThat(jdbc.queryForList("SELECT username, reserved_until FROM profile_username_reservations")).containsExactly(
                    Map.of("username", SocialFixture.username(target), "reserved_until", ts(clock.instant().plus(Duration.ofDays(30)))));
            assertThat(jdbc.queryForMap("SELECT * FROM email_verifications")).containsEntry("failed_attempts", 0)
                    .containsEntry("verified_at", ts(clock.instant())).containsEntry("consumed_at", ts(clock.instant()));
        }

        @Test
        @DisplayName("READY 이미지는 미첨부까지 DELETING과 삭제 작업이 되고, 다른 상태와 다른 프로필의 이미지는 그대로다")
        void queuesImages() throws Exception {
            fillAll();
            for (String status : List.of("PENDING", "FAILED", "DELETING")) {
                p.media(target, status, null);
            }
            List<String> ready = jdbc.queryForList("SELECT storage_key FROM media WHERE owner_profile_id = ? AND status = 'READY' ORDER BY 1",
                    String.class, target);
            assertThat(ready).as("프로필, 기록, 게시글, 미첨부 사진").hasSize(4);
            List<String> untouched = rows("media", "NOT (owner_profile_id = ? AND status = 'READY')", target);

            deleted(delete(target, challenge, CODE, null));

            assertThat(rows("media", "storage_key <> ALL (string_to_array(?, ','))", String.join(",", ready))).isEqualTo(untouched);
            assertThat(jdbc.queryForList("SELECT storage_key FROM media WHERE owner_profile_id = ? AND status = 'DELETING' AND updated_at = ? "
                    + "AND storage_key = ANY (string_to_array(?, ','))", String.class, target, ts(NOW), String.join(",", ready))).hasSize(4);
            assertThat(p.deletionJobs()).extracting(job -> job.get("object_key")).isEqualTo(ready);
            assertThat(p.deletionJobs()).allSatisfy(job -> assertThat(job).containsEntry("owner_profile_id", target)
                    .containsEntry("status", "QUEUED").containsEntry("attempt_count", 0).containsEntry("account_purge_job_id", null)
                    .containsEntry("bucket_code", "media"));
        }

        @Test
        @DisplayName("기본 프로필을 지우면 요청한 프로필이 기본이 되고, 쓰던 탭은 409, 갱신하면 기본 프로필의 토큰을 받는다")
        void movesDefault() throws Exception {
            UUID third = f.profile(account, "PUBLIC");
            String refresh = refreshToken();

            deleted(delete(me, challenge(me, session), CODE, third));

            assertThat(jdbc.queryForList("SELECT id FROM profiles WHERE is_default AND account_id = ?", UUID.class, account)).containsExactly(third);
            f.assertError(f.send("GET", "/me/profile", bearer(me, session), null), 409, "PROFILE_UNAVAILABLE");
            assertThat(memberSessionService.refresh(refresh, null).profileId()).isEqualTo(third);
        }

        @Test
        @DisplayName("기본이 아닌 프로필을 지울 때 보낸 대체 프로필은 쓰지 않는다")
        void ignoresReplacement() throws Exception {
            UUID third = f.profile(account, "PUBLIC");
            deleted(delete(target, challenge, CODE, third));
            deleted(delete(third, challenge(third, session), CODE, other));

            assertThat(jdbc.queryForList("SELECT id FROM profiles WHERE is_default AND account_id = ?", UUID.class, account)).containsExactly(me);
        }
    }

    /** 뒤 순서의 잘못을 함께 넣어 앞 오류가 나오는지 본다. 코드보다 앞에서 거절하면 입력 횟수를 쓰지 않는다. */
    @Nested
    @DisplayName("인증 → 본문 → 대상 → 마지막 프로필 → 대체 프로필 → 코드 순서로 확인하고, 거절하면 아무것도 바뀌지 않는다")
    class Rejected {

        @Test
        @DisplayName("토큰이 없으면 본문이 틀려도 401")
        void anonymous() throws Exception {
            unchanged(() -> f.send("POST", path(target), null, "{}"), 401, "AUTHENTICATION_REQUIRED");
        }

        @Test
        @DisplayName("로그아웃했거나 다른 계정의 세션이면 없는 프로필이어도 401 SESSION_UNAVAILABLE")
        void unusableSession() throws Exception {
            UUID othersSession = session(f.account("ACTIVE"));
            memberSessionService.logoutSession(session);

            unchanged(() -> delete(UUID.randomUUID(), challenge, CODE, null), 401, "SESSION_UNAVAILABLE");
            unchanged(() -> delete(me, othersSession, target, body(challenge, CODE, null)), 401, "SESSION_UNAVAILABLE");
        }

        /** 토큰 인증은 본문보다 먼저지만, 세션 행은 잠근 트랜잭션에서 봐야 해서 본문 다음이다(ProfileDeletionController). */
        @Test
        @DisplayName("로그아웃한 세션이라도 토큰이 유효하면 본문 형식을 먼저 확인해 400")
        void unusableSessionWithInvalidBody() throws Exception {
            memberSessionService.logoutSession(session);

            unchanged(() -> delete(me, session, target, "{}"), 400, "VALIDATION_FAILED");
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "{}", "{\"challengeId\":\"CH\"}", "{\"code\":\"135790\"}", "{\"challengeId\":\"CH\",\"code\":\"13579\"}",
                "{\"challengeId\":\"CH\",\"code\":\"1357900\"}", "{\"challengeId\":\"CH\",\"code\":135790}", "{\"challengeId\":\"1\",\"code\":\"135790\"}",
                "{\"challengeId\":\"CH\",\"code\":\"135790\",\"replacementDefaultProfileId\":null}",
                "{\"challengeId\":\"CH\",\"code\":\"135790\",\"replacementDefaultProfileId\":\"x\"}"})
        @DisplayName("본문 형식이 틀리면 없는 프로필이어도 400 VALIDATION_FAILED")
        void invalidBody(String body) throws Exception {
            unchanged(() -> delete(me, session, UUID.randomUUID(), body.replace("CH", challenge.toString())), 400, "VALIDATION_FAILED");
        }

        @Test
        @DisplayName("마지막 프로필만 남은 계정이어도 남의 프로필과 없는 프로필은 404, 지운 프로필은 409 PROFILE_UNAVAILABLE")
        void targetFirst() throws Exception {
            f.deleteProfile(target);

            unchanged(() -> delete(other, challenge, WRONG, null), 404, "NOT_FOUND");
            unchanged(() -> delete(UUID.randomUUID(), challenge, WRONG, null), 404, "NOT_FOUND");
            unchanged(() -> delete(target, challenge, WRONG, null), 409, "PROFILE_UNAVAILABLE");
        }

        @Test
        @DisplayName("마지막 활성 프로필이면 대체 프로필이 없어도 409 LAST_PROFILE")
        void lastProfile() throws Exception {
            f.deleteProfile(target);
            UUID mine = challenge(me, session);

            unchanged(() -> delete(me, mine, WRONG, null), 409, "LAST_PROFILE");
            unchanged(() -> delete(me, mine, CODE, target), 409, "LAST_PROFILE");
        }

        @Test
        @DisplayName("기본 프로필을 지우는데 대체 프로필이 없거나 자신, 남의 것, 지운 것, 없는 것이면 400 VALIDATION_FAILED")
        void invalidReplacement() throws Exception {
            UUID gone = f.profile(account, "PUBLIC");
            f.deleteProfile(gone);
            UUID mine = challenge(me, session);

            for (UUID replacement : new UUID[] {null, me, other, gone, UUID.randomUUID()}) {
                unchanged(() -> delete(me, mine, WRONG, replacement), 400, "VALIDATION_FAILED");
                unchanged(() -> delete(me, mine, CODE, replacement), 400, "VALIDATION_FAILED");
            }
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource(delimiter = '|', value = {"만료 | expires_at = timestamptz '2026-12-11T03:00:00Z'", "소비 | consumed_at = now()",
                "폐기 | invalidated_at = now()", "활성화 전 | issued_at = NULL", "다른 프로필 | target_id = gen_random_uuid()",
                "같은 계정의 다른 세션 | session_id = (SELECT id FROM member_sessions WHERE id <> email_verifications.session_id)",
                "다른 용도 | purpose = 'WITHDRAWAL_REQUEST', target_type = 'ACCOUNT'"})
        @DisplayName("쓸 수 없는 코드는 맞아도 409 EMAIL_CHALLENGE_UNAVAILABLE")
        void unusableChallenge(String reason, String change) throws Exception {
            session(account);
            jdbc.update("UPDATE email_verifications SET " + change);

            unchanged(() -> delete(target, challenge, CODE, null), 409, "EMAIL_CHALLENGE_UNAVAILABLE");
        }

        private void unchanged(Callable<HttpResponse<String>> request, int status, String code) throws Exception {
            Map<String, List<String>> before = snapshot(List.of("email_verifications", "profiles"));

            f.assertError(request.call(), status, code);

            assertThat(snapshot(List.of("email_verifications", "profiles"))).isEqualTo(before);
        }
    }

    @Nested
    @DisplayName("코드가 틀리면")
    class WrongCode {

        @Test
        @DisplayName("400 EMAIL_CODE_INVALID이고 실패 횟수만 남으며, 맞는 코드를 다시 넣으면 지운다")
        void countsFailure() throws Exception {
            fillAll();
            Map<String, List<String>> before = everything();

            f.assertError(delete(target, challenge, WRONG, null), 400, "EMAIL_CODE_INVALID");

            assertThat(everything()).isEqualTo(before);
            assertThat(failedAttempts()).isEqualTo(1);
            deleted(delete(target, challenge, CODE, null));
        }

        @Test
        @DisplayName("10번째는 409이고 그 뒤에는 맞는 코드도 409")
        void tenthFailure() throws Exception {
            for (int i = 1; i <= 9; i++) {
                f.assertError(delete(target, challenge, WRONG, null), 400, "EMAIL_CODE_INVALID");
            }

            f.assertError(delete(target, challenge, WRONG, null), 409, "EMAIL_CHALLENGE_UNAVAILABLE");

            assertThat(failedAttempts()).isEqualTo(10);
            f.assertError(delete(target, challenge, CODE, null), 409, "EMAIL_CHALLENGE_UNAVAILABLE");
            assertThat(status(target)).isEqualTo("ACTIVE");
        }
    }

    /** 마지막에 하는 파일 삭제 작업 등록을 제약으로 실패시킨다. 그 앞의 정리와 코드 소비까지 모두 되돌아가야 한다. */
    @Test
    @DisplayName("정리 도중 실패하면 500이고 코드 소비까지 되돌려, 같은 코드로 다시 지울 수 있다")
    void rollsBackEverything() throws Exception {
        fillAll();
        Map<String, List<String>> before = everything();
        List<String> codes = rows("email_verifications", "true");
        List<String> restrictions = rows("moderation_actions", "true");
        owner.execute("ALTER TABLE media_deletion_jobs ADD CONSTRAINT test_failure CHECK (false) NOT VALID");

        assertThat(delete(target, challenge, CODE, null).statusCode()).isEqualTo(500);

        assertThat(everything()).isEqualTo(before);
        assertThat(rows("email_verifications", "true")).isEqualTo(codes);
        assertThat(rows("moderation_actions", "true")).isEqualTo(restrictions);
        owner.execute("ALTER TABLE media_deletion_jobs DROP CONSTRAINT test_failure");
        deleted(delete(target, challenge, CODE, null));
    }

    /** 다른 트랜잭션이 잠금을 쥔 자리에 요청을 세웠다가 푼다. */
    @Nested
    @DisplayName("동시에 실행하면")
    class Concurrent {

        private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

        @AfterEach
        void close() {
            pool.close();
        }

        @Test
        @DisplayName("같은 코드로 두 번 지워도 한 번만 지운다")
        void sameCodeTwice() throws Exception {
            p.media(target);
            Future<HttpResponse<String>> first;
            Future<HttpResponse<String>> second;
            try (HeldLock lock = HeldLock.on(lockAccount())) {
                first = pool.submit(() -> delete(target, challenge, CODE, null));
                second = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(2);
            }

            assertThat(List.of(first.get().statusCode(), second.get().statusCode())).containsExactlyInAnyOrder(204, 409);
            assertThat(p.deletionJobs()).hasSize(1);
        }

        @Test
        @DisplayName("남은 두 프로필을 함께 지워도 하나는 활성 기본 프로필로 남는다")
        void twoProfiles() throws Exception {
            UUID mine = challenge(me, session);
            Future<HttpResponse<String>> first;
            Future<HttpResponse<String>> second;
            try (HeldLock lock = HeldLock.on(lockAccount())) {
                first = pool.submit(() -> delete(target, challenge, CODE, null));
                second = pool.submit(() -> delete(me, mine, CODE, target));
                lock.awaitWaiters(2);
            }

            assertThat(List.of(first.get().statusCode(), second.get().statusCode())).containsExactlyInAnyOrder(204, 409);
            assertThat(jdbc.queryForList("SELECT is_default FROM profiles WHERE account_id = ? AND status = 'ACTIVE'", Boolean.class, account))
                    .containsExactly(true);
        }

        /** 관계 행을 같은 순서로 잠그지 않으면 교착될 수 있다. */
        @Test
        @DisplayName("서로 관계가 있는 두 계정의 프로필을 함께 지워도 둘 다 끝난다")
        void relatedProfiles() throws Exception {
            relate(target, other);
            UUID othersAccount = accountOf(other);
            f.profile(othersAccount, "PUBLIC");
            UUID rest = jdbc.queryForObject("SELECT id FROM profiles WHERE account_id = ? AND NOT is_default", UUID.class, othersAccount);
            UUID othersSession = session(othersAccount);
            UUID othersChallenge = challenge(other, othersSession);
            Future<HttpResponse<String>> first;
            Future<HttpResponse<String>> second;
            try (HeldLock lock = HeldLock.on("SELECT id FROM follow_requests FOR UPDATE")) {
                first = pool.submit(() -> delete(target, challenge, CODE, null));
                second = pool.submit(() -> delete(other, othersSession, other, body(othersChallenge, CODE, rest)));
                lock.awaitWaiters(2);
            }

            deleted(first.get());
            deleted(second.get());
        }

        /**
         * 위 테스트는 공유하는 팔로우 요청에서 먼저 줄을 서므로 나머지 관계 행의 순서를 보지 못한다(PR #84 리뷰).
         * 앞 순서의 행을 쥔 채 삭제를 세우고, 삭제가 뒤 순서의 행을 먼저 잡지 않았는지 본다. 먼저 잡았다면 두 삭제가 서로 기다릴 수 있다.
         * 뒤 순서의 행을 먼저 넣는 이유: 정렬이 빠지면 저장된 순서대로 잠그기 쉬워 차이가 드러난다.
         */
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"follows", "profile_blocks", "notifications"})
        @DisplayName("관계와 알림 행은 정해진 순서대로 잠근다")
        void locksRelationsInOrder(String table) throws Exception {
            String first;
            String second;
            if (table.equals("notifications")) {
                List<UUID> ids = List.of(UUID.fromString("ffffffff-0000-7000-8000-000000000000"), UUID.fromString("00000000-0000-7000-8000-000000000001"));
                for (UUID id : ids) {
                    jdbc.update("UPDATE notifications SET id = ? WHERE id = ?", id, f.notification(target, other, "FOLLOWER_ADDED", null, null));
                }
                first = "id = '" + ids.get(1) + "'";
                second = "id = '" + ids.get(0) + "'";
            } else {
                boolean follows = table.equals("follows");
                String from = follows ? "follower_profile_id" : "blocker_profile_id";
                UUID low = target.toString().compareTo(other.toString()) < 0 ? target : other;
                UUID high = low.equals(target) ? other : target;
                for (UUID actor : List.of(high, low)) {
                    UUID counterpart = actor.equals(low) ? high : low;
                    if (follows) {
                        f.follow(actor, counterpart, false);
                    } else {
                        f.block(actor, counterpart);
                    }
                }
                first = from + " = '" + low + "'";
                second = from + " = '" + high + "'";
            }
            Future<HttpResponse<String>> deletion;
            try (HeldLock lock = HeldLock.on("SELECT 1 FROM " + table + " WHERE " + first + " FOR UPDATE")) {
                deletion = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(1);
                lock.execute("SELECT 1 FROM " + table + " WHERE " + second + " FOR UPDATE NOWAIT");
            }

            deleted(deletion.get());
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource({"지우는 프로필의 팔로우, PUT, /me/follows/OTHER, TARGET, 409", "지우는 프로필의 차단, PUT, /me/blocks/OTHER, TARGET, 409",
                "지우는 프로필에게 팔로우, PUT, /me/follows/TARGET, OTHER, 404", "지우는 프로필을 차단, PUT, /me/blocks/TARGET, OTHER, 404",
                "게시글 작성, POST, /places/PLACE/posts, TARGET, 409", "장소 기록, PATCH, /me/place-records/PLACE, TARGET, 409"})
        @DisplayName("삭제가 커밋되기를 기다린 쓰기는 거절되고 지운 프로필의 행을 만들지 않는다")
        void writeAfterDeletion(String name, String method, String path, String actor, int status) throws Exception {
            UUID place = p.place("장소");
            UUID media = p.media(target);
            String body = method.equals("POST") ? "{\"text\":\"글\",\"photoIds\":[]}" : method.equals("PATCH") ? "{\"memo\":\"메모\"}" : null;
            String to = path.replace("OTHER", other.toString()).replace("TARGET", target.toString()).replace("PLACE", place.toString());
            Future<HttpResponse<String>> deletion;
            Future<HttpResponse<String>> write;
            try (HeldLock lock = HeldLock.on("SELECT id FROM media WHERE id = '" + media + "' FOR UPDATE")) {
                deletion = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(1);
                write = pool.submit(() -> write(method, to, f.bearer(actor.equals("TARGET") ? target : other), body));
                lock.awaitWaiters(2);
            }

            deleted(deletion.get());
            f.assertError(write.get(), status, status == 409 ? "PROFILE_UNAVAILABLE" : "NOT_FOUND");
            CLEANED.keySet().forEach(table -> assertThat(rows(table, "true")).as(table).isEmpty());
        }

        /** 팔로우가 실제로 쥐는 잠금과 만드는 행을 SQL로 흉내 낸다. */
        @Test
        @DisplayName("먼저 시작한 팔로우가 커밋되기를 기다렸다가 그 팔로우까지 지운다")
        void afterFollow() throws Exception {
            Future<HttpResponse<String>> deletion;
            try (HeldLock lock = HeldLock.on("SELECT id FROM profiles WHERE id IN ('" + target + "', '" + other + "') ORDER BY id FOR NO KEY UPDATE; "
                    + "INSERT INTO follows (follower_profile_id, followed_profile_id, created_at) VALUES ('" + target + "', '" + other + "', now())")) {
                deletion = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(1);
                lock.commit();
            }

            deleted(deletion.get());
            assertThat(rows("follows", "true")).isEmpty();
        }

        /** 메모만 바꾸면 계정 행을 잠그지 않는다. 기록을 만들며 장소 행을 확인하는 자리(외래 키)에 세워 커밋 전에 삭제가 들어오게 한다. */
        @Test
        @DisplayName("먼저 시작한 장소 기록 변경이 커밋되기를 기다렸다가 그 기록까지 지운다")
        void afterRecord() throws Exception {
            UUID place = p.place("장소");
            Future<HttpResponse<String>> write;
            Future<HttpResponse<String>> deletion;
            try (HeldLock lock = HeldLock.on("SELECT id FROM places WHERE id = '" + place + "' FOR UPDATE")) {
                write = pool.submit(() -> write("PATCH", "/me/place-records/" + place, f.bearer(target), "{\"memo\":\"메모\"}"));
                lock.awaitWaiters(1);
                deletion = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(2);
            }

            assertThat(write.get().statusCode()).isEqualTo(200);
            deleted(deletion.get());
            assertThat(rows("profile_places", "true")).isEmpty();
        }

        /**
         * 상대가 공개로 바꾸면 요청 행들을 잠근 채 팔로우를 만들며 요청자 프로필에 KEY SHARE를 건다(FollowRequestRepository의 일괄 승인).
         * 먼저 처리되는 다른 요청자에서 멈춰 세워 그 사이에 삭제가 들어오게 한다. 삭제가 프로필을 FOR UPDATE로 쥔 채 요청 행을 기다리면 교착된다.
         */
        @Test
        @DisplayName("상대가 공개로 바꾸며 자동 승인하는 중이어도 교착되지 않고, 승인으로 생긴 팔로우와 알림도 지운다")
        void autoApproval() throws Exception {
            f.setVisibility(other, "PRIVATE");
            UUID first = f.member();
            f.request(new UUID(0, 1), first, other, "PENDING", NOW);
            f.request(new UUID(0, 2), target, other, "PENDING", NOW);
            Future<HttpResponse<String>> open;
            Future<HttpResponse<String>> deletion;
            try (HeldLock lock = HeldLock.on("SELECT id FROM profiles WHERE id = '" + first + "' FOR UPDATE")) {
                open = pool.submit(() -> f.send("PATCH", "/me/profile", f.bearer(other), "{\"visibility\":\"public\"}"));
                lock.awaitWaiters(1);
                deletion = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(2);
            }

            assertThat(open.get().statusCode()).isEqualTo(200);
            deleted(deletion.get());
            assertThat(f.following(first, other)).isTrue();
            for (String table : List.of("follows", "follow_requests", "notifications")) {
                assertThat(rows(table, CLEANED.get(table), target)).as(table).isEmpty();
            }
        }

        /** 남는 프로필이 target뿐이라, 토큰의 프로필을 다시 확인하지 않으면 LAST_PROFILE이 나온다. */
        @Test
        @DisplayName("토큰의 프로필이 먼저 지워지면 기다렸다가 409 PROFILE_UNAVAILABLE이고 지우지 않는다")
        void afterActorDeletion() throws Exception {
            Future<HttpResponse<String>> deletion;
            try (HeldLock lock = HeldLock.on(lockAccount() + "; UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, "
                    + "nickname = NULL, visibility = NULL, deleted_at = now() WHERE id = '" + me + "'")) {
                deletion = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(1);
                lock.commit();
            }

            f.assertError(deletion.get(), 409, "PROFILE_UNAVAILABLE");
            assertThat(status(target)).isEqualTo("ACTIVE");
        }

        @Test
        @DisplayName("로그아웃이 먼저면 기다렸다가 401이고 지우지 않는다")
        void afterLogout() throws Exception {
            Future<HttpResponse<String>> deletion;
            try (HeldLock lock = HeldLock.on("UPDATE member_sessions SET revoked_at = now(), revoke_reason = 'LOGOUT' WHERE id = '" + session + "'")) {
                deletion = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(1);
                lock.commit();
            }

            f.assertError(deletion.get(), 401, "SESSION_UNAVAILABLE");
            assertThat(status(target)).isEqualTo("ACTIVE");
        }

        @Test
        @DisplayName("삭제가 먼저면 로그아웃이 기다렸다가 둘 다 끝난다")
        void beforeLogout() throws Exception {
            UUID media = p.media(target);
            Future<HttpResponse<String>> deletion;
            Future<?> logout;
            try (HeldLock lock = HeldLock.on("SELECT id FROM media WHERE id = '" + media + "' FOR UPDATE")) {
                deletion = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(1);
                logout = pool.submit(() -> memberSessionService.logoutSession(session));
                lock.awaitWaiters(2);
            }

            deleted(deletion.get());
            logout.get();
            assertThat(jdbc.queryForObject("SELECT revoked_at IS NOT NULL FROM member_sessions WHERE id = ?", Boolean.class, session)).isTrue();
        }

        /** 마지막 잠금(이미지)을 기다리는 동안 시각이 흐른다. 시각을 잠금 앞에서 읽으면 옛 시각으로 통과하거나 저장한다. */
        @ParameterizedTest(name = "{0}초 뒤 → {1}")
        @CsvSource({"60, 204,", "300, 401, SESSION_UNAVAILABLE", "600, 409, EMAIL_CHALLENGE_UNAVAILABLE"})
        @DisplayName("잠금을 기다리는 동안 세션이나 코드가 만료되면 거절하고, 저장하는 시각은 잠금을 얻은 뒤의 시각이다")
        void timePasses(int seconds, int status, String code) throws Exception {
            UUID media = p.media(target);
            if (status == 401) {
                jdbc.update("UPDATE member_sessions SET idle_expires_at = ? WHERE id = ?", ts(NOW.plusSeconds(seconds)), session);
            }
            List<String> codes = rows("email_verifications", "true");
            Future<HttpResponse<String>> deletion;
            try (HeldLock lock = HeldLock.on("SELECT id FROM media WHERE id = '" + media + "' FOR UPDATE")) {
                deletion = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(1);
                clock.set(NOW.plusSeconds(seconds));
            }

            if (code == null) {
                deleted(deletion.get());
                assertThat(jdbc.queryForMap("SELECT deleted_at FROM profiles WHERE id = ?", target)).containsEntry("deleted_at", ts(clock.instant()));
                return;
            }
            f.assertError(deletion.get(), status, code);
            assertThat(status(target)).isEqualTo("ACTIVE");
            assertThat(rows("email_verifications", "true")).isEqualTo(codes);
        }

        /** 틀린 횟수는 거절해도 커밋하므로, 코드를 확인하기 전에 세션을 다시 보지 않으면 만료된 세션의 요청이 횟수를 쓴다(PR #84 리뷰). */
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"profiles", "email_verifications"})
        @DisplayName("대상이나 코드의 잠금을 기다리는 동안 세션이 만료되면 코드가 틀려도 401이고 실패 횟수를 쓰지 않는다")
        void sessionExpiresBeforeWrongCode(String table) throws Exception {
            jdbc.update("UPDATE member_sessions SET idle_expires_at = ? WHERE id = ?", ts(NOW.plusSeconds(300)), session);
            Future<HttpResponse<String>> deletion;
            try (HeldLock lock = HeldLock.on("SELECT id FROM " + table + " WHERE id IN ('" + target + "', '" + challenge + "') FOR UPDATE")) {
                deletion = pool.submit(() -> delete(target, challenge, WRONG, null));
                lock.awaitWaiters(1);
                clock.set(NOW.plusSeconds(300));
            }

            f.assertError(deletion.get(), 401, "SESSION_UNAVAILABLE");
            assertThat(failedAttempts()).isZero();
            assertThat(status(target)).isEqualTo("ACTIVE");
        }

        /** 잠금을 하나 얻을 때마다 검사하면, 그 검사가 세션보다 먼저 거절한다. 문서의 순서는 세션이 대상과 코드보다 먼저다(PR #84 리뷰). */
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"없는 코드", "지운 프로필", "마지막 프로필"})
        @DisplayName("대상의 잠금을 기다리는 동안 세션이 만료되면 다른 거절 사유가 있어도 401")
        void sessionExpiresBeforeOtherRejection(String reason) throws Exception {
            jdbc.update("UPDATE member_sessions SET idle_expires_at = ? WHERE id = ?", ts(NOW.plusSeconds(300)), session);
            UUID deleting = reason.equals("마지막 프로필") ? me : target;
            if (!reason.equals("없는 코드")) {
                f.deleteProfile(target);
            }
            Future<HttpResponse<String>> deletion;
            try (HeldLock lock = HeldLock.on("SELECT id FROM profiles WHERE id = '" + deleting + "' FOR UPDATE")) {
                deletion = pool.submit(() -> delete(deleting, UUID.randomUUID(), CODE, null));
                lock.awaitWaiters(1);
                clock.set(NOW.plusSeconds(300));
            }

            f.assertError(deletion.get(), 401, "SESSION_UNAVAILABLE");
        }

        /** 관계를 지우는 문장도 행 잠금을 기다린다. 만료 확인이 그보다 앞이면 만료된 세션의 삭제가 커밋된다(PR #84 리뷰). */
        @Test
        @DisplayName("관계를 지우며 기다리는 동안 세션이 만료되면 401이고 이미 지운 것과 코드 소비를 모두 되돌린다")
        void sessionExpiresWhileDeletingRelations() throws Exception {
            fillAll();
            jdbc.update("UPDATE member_sessions SET idle_expires_at = ? WHERE id = ?", ts(NOW.plusSeconds(300)), session);
            Map<String, List<String>> before = everything();
            Future<HttpResponse<String>> deletion;
            try (HeldLock lock = HeldLock.on("SELECT 1 FROM profile_blocks FOR UPDATE")) {
                deletion = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(1);
                clock.set(NOW.plusSeconds(300));
            }

            f.assertError(deletion.get(), 401, "SESSION_UNAVAILABLE");
            assertThat(everything()).isEqualTo(before);
        }

        /** 관리자가 해제하는 중이면 제한 종료가 기다린다. 만료 확인이 제한 종료보다 앞이면 만료된 세션이나 코드의 삭제가 커밋된다. */
        @ParameterizedTest(name = "{0}초 뒤 → {1}")
        @CsvSource({"300, 401, SESSION_UNAVAILABLE", "600, 409, EMAIL_CHALLENGE_UNAVAILABLE"})
        @DisplayName("제한 종료를 기다리는 동안 세션이나 코드가 만료되면 거절하고 모두 되돌려, 제한도 진행 중으로 남는다")
        void expiresWhileEndingRestriction(int seconds, int status, String code) throws Exception {
            fillAll();
            if (status == 401) {
                jdbc.update("UPDATE member_sessions SET idle_expires_at = ? WHERE id = ?", ts(NOW.plusSeconds(seconds)), session);
            }
            Map<String, List<String>> before = everything();
            List<String> codes = rows("email_verifications", "true");
            List<String> restrictions = rows("moderation_actions", "true");
            Future<HttpResponse<String>> deletion;
            try (HeldLock lock = HeldLock.on("SELECT 1 FROM moderation_actions WHERE target_id = ? FOR UPDATE", target)) {
                deletion = pool.submit(() -> delete(target, challenge, CODE, null));
                lock.awaitWaiters(1);
                clock.set(NOW.plusSeconds(seconds));
            }

            f.assertError(deletion.get(), status, code);
            assertThat(everything()).isEqualTo(before);
            assertThat(rows("email_verifications", "true")).isEqualTo(codes);
            assertThat(rows("moderation_actions", "true")).isEqualTo(restrictions);
        }

        private String lockAccount() {
            return "SELECT id FROM accounts WHERE id = '" + account + "' FOR NO KEY UPDATE";
        }
    }

    // ---- 데이터 준비

    /** 지울 프로필, 같은 계정의 다른 프로필, 다른 계정의 프로필에 같은 종류의 행을 모두 넣는다. */
    private void fillAll() {
        for (UUID profile : List.of(target, me, other)) {
            fill(profile);
        }
        UUID stranger = f.member();
        relate(target, other);
        relate(target, me);
        relate(me, other);
        relate(stranger, other);
        f.restrict(target, null);
        f.restrict(other, null);
    }

    private void fill(UUID profile) {
        UUID place = p.place("장소");
        f.media(profile);
        p.media(profile);
        p.record(profile, place).saved(NOW, null).memo("메모")
                .review(UUID.randomUUID(), 1, new BigDecimal("4.5"), "리뷰", List.of(p.media(profile, "READY", null))).insert();
        p.postPhoto(profile, place, p.media(profile, "READY", null));
        jdbc.update("INSERT INTO post_creation_keys (profile_id, key, request_digest, post_id, expires_at) "
                + "SELECT author_profile_id, 'key', ?, id, ? FROM posts WHERE author_profile_id = ?", new byte[32], ts(NOW.plus(Duration.ofDays(1))), profile);
        UUID snapshot = UUID.randomUUID();
        owner.update("INSERT INTO report_snapshots (id, target_type, target_id, target_version, payload, created_at) VALUES (?, 'PROFILE', ?, 1, '{}', ?)",
                snapshot, profile, ts(NOW));
        UUID reporter = profile.equals(target) ? other : target;
        owner.update("INSERT INTO reports (id, snapshot_id, owner_profile_id_at_report, owner_account_id_at_report, reporter_profile_id, reason_code, "
                        + "created_at, retain_until) VALUES (gen_random_uuid(), ?, ?, ?, ?, 'SPAM', ?, ?)",
                snapshot, profile, accountOf(profile), reporter, ts(NOW), ts(NOW.plus(Duration.ofDays(90))));
    }

    /** 두 방향의 팔로우, 요청, 차단, 알림을 넣는다. */
    private void relate(UUID a, UUID b) {
        f.follow(a, b, true);
        f.follow(b, a, false);
        f.block(a, b);
        f.block(b, a);
        f.notification(b, a, "FOLLOW_REQUEST_RECEIVED", f.request(a, b, "PENDING"), null);
        f.notification(b, a, "FOLLOW_REQUEST_APPROVED", f.request(b, a, "APPROVED"), NOW);
        f.notification(a, b, "FOLLOWER_ADDED", null, null);
    }

    private UUID session(UUID accountId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO member_sessions (id, account_id, created_at, last_seen_at, idle_expires_at, absolute_expires_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", id, accountId, ts(NOW), ts(NOW), ts(NOW.plus(Duration.ofDays(7))), ts(NOW.plus(Duration.ofDays(30))));
        return id;
    }

    private String refreshToken() {
        RandomToken token = RandomToken.generate();
        jdbc.update("INSERT INTO member_refresh_tokens (id, session_id, token_hash, status, issued_at, expires_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                UUID.randomUUID(), session, token.hash(), ts(NOW), ts(NOW.plus(Duration.ofDays(7))));
        return token.value();
    }

    /** 지금 발급돼 10분 뒤 만료되는 활성 코드 CODE. 발송은 ProfileDeletionChallengeTest가 확인한다. */
    private UUID challenge(UUID profile, UUID sessionId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO email_verifications (id, purpose, target_type, target_id, email, session_id, secret_digest, send_status, "
                        + "send_deadline_at, accepted_at, issued_at, expires_at) VALUES (?, 'PROFILE_DELETE', 'PROFILE', ?, 'a@example.com', ?, ?, 'ACCEPTED', ?, ?, ?, ?)",
                id, profile, sessionId, digester.digest(new VerificationCode(CODE)), ts(NOW), ts(NOW), ts(NOW), ts(NOW.plus(Duration.ofMinutes(10))));
        return id;
    }

    // ---- 노출 제한 확인

    private List<UUID> activeRestrictions(UUID profile) {
        return jdbc.queryForList("SELECT id FROM moderation_actions WHERE subject_profile_id = ? AND ended_at IS NULL", UUID.class, profile);
    }

    private List<String> restrictionsExcept(List<UUID> ids) {
        return rows("moderation_actions", "id <> ALL (string_to_array(?, ',')::uuid[])", joined(ids));
    }

    /** ids의 제한만 끝나 90일 보관되고, 나머지 행은 others 그대로인지 본다. */
    private void assertEndedOnly(List<UUID> ids, List<String> others) {
        assertThat(restrictionsExcept(ids)).isEqualTo(others);
        assertThat(rows("moderation_actions", "id = ANY (string_to_array(?, ',')::uuid[]) AND retain_until = ended_at + interval '90 days'",
                joined(ids))).hasSameSizeAs(ids);
    }

    private static String joined(List<UUID> ids) {
        return String.join(",", ids.stream().map(UUID::toString).toList());
    }

    // ---- 요청과 DB 조회

    private static String path(UUID profile) {
        return "/me/profiles/" + profile + "/deletion";
    }

    private static String body(UUID challengeId, String code, UUID replacement) {
        return "{\"challengeId\":\"" + challengeId + "\",\"code\":\"" + code + "\""
                + (replacement == null ? "" : ",\"replacementDefaultProfileId\":\"" + replacement + "\"") + "}";
    }

    private HttpResponse<String> delete(UUID profile, UUID challengeId, String code, UUID replacement) throws Exception {
        return delete(me, session, profile, body(challengeId, code, replacement));
    }

    private HttpResponse<String> delete(UUID actor, UUID sessionId, UUID profile, String body) throws Exception {
        return f.send("POST", path(profile), bearer(actor, sessionId), body);
    }

    private String bearer(UUID profile, UUID sessionId) {
        Instant now = clock.instant();
        return "Bearer " + issuer.issue(accountOf(profile), sessionId, profile, 1, now, now.plus(Duration.ofDays(1))).value();
    }

    /** 게시글 작성에 필요한 Idempotency-Key를 함께 보낸다. */
    private HttpResponse<String> write(String method, String path, String bearer, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
                .header("Authorization", bearer).header("Content-Type", "application/json").header("Idempotency-Key", "key-" + UUID.randomUUID())
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void deleted(HttpResponse<String> res) {
        assertThat(res.statusCode()).isEqualTo(204);
        assertThat(res.body()).isEmpty();
        f.assertNoStore(res);
    }

    private UUID accountOf(UUID profile) {
        return jdbc.queryForObject("SELECT account_id FROM profiles WHERE id = ?", UUID.class, profile);
    }

    private String status(UUID profile) {
        return jdbc.queryForObject("SELECT status FROM profiles WHERE id = ?", String.class, profile);
    }

    private int failedAttempts() {
        return jdbc.queryForObject("SELECT failed_attempts FROM email_verifications", Integer.class);
    }

    /** 조건에 맞는 행 전체를 글자로 바꿔 정렬한 목록 */
    private List<String> rows(String table, String condition, Object... args) {
        return owner.queryForList("SELECT t::text FROM " + table + " t WHERE " + condition + " ORDER BY 1", String.class, args);
    }

    private Map<String, List<String>> snapshot(List<String> tables) {
        Map<String, List<String>> rows = new LinkedHashMap<>();
        tables.forEach(table -> rows.put(table, rows(table, "true")));
        return rows;
    }

    /** 코드를 뺀, 삭제가 바꾸는 모든 테이블 */
    private Map<String, List<String>> everything() {
        Map<String, List<String>> rows = snapshot(List.copyOf(CLEANED.keySet()));
        rows.putAll(snapshot(List.of("profiles", "profile_username_reservations", "media", "media_deletion_jobs")));
        return rows;
    }
}
