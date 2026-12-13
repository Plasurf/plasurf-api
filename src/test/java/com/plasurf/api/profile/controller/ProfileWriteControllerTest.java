package com.plasurf.api.profile.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static com.plasurf.api.social.controller.SocialFixture.username;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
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
import tools.jackson.databind.JsonNode;

/**
 * 프로필 수정, 추가, 기본 지정을 실제 DB와 HTTP로 확인한다. 실패한 요청은 응답과 함께 쓰기가 건드리는 테이블 전체가 그대로인지 본다(unchanged).
 * 기준: plasurf-docs design/api/profiles.md "내 프로필 수정", "새 프로필 생성", "기본 프로필 지정", openapi member/profiles.yaml updateMyProfile,
 *       createProfile, setDefaultProfile, design/data-model.md profiles, profile_username_reservations, follow_requests, media,
 *       policies/product-policy.md "프로필 정보", "팔로우와 요청 처리"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("프로필 쓰기 API")
class ProfileWriteControllerTest {

    /** 준비한 행의 시각(NOW)과 쓰기의 시각을 구분하려고 요청은 이 시각에 보낸다. */
    private static final Instant LATER = NOW.plusSeconds(60);

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    FixedTestClock.Adjustable clock;

    private SocialFixture f;
    private PlaceFixture p;
    private UUID account;
    private UUID me;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        p = new PlaceFixture(jdbc);
        clear();
        account = f.account("ACTIVE");
        me = f.profile(account, "PUBLIC");
        clock.set(LATER);
    }

    @AfterEach
    void tearDown() {
        clock.reset();
        clear();
    }

    private void clear() {
        p.clear(f);
        jdbc.update("DELETE FROM profile_username_reservations");
    }

    // ---- 요청과 DB 조회

    private HttpResponse<String> patch(String body) throws Exception {
        return patch(me, body);
    }

    private HttpResponse<String> patch(UUID profile, String body) throws Exception {
        return f.send("PATCH", "/me/profile", f.bearer(profile), body);
    }

    private HttpResponse<String> create(UUID profile, String body) throws Exception {
        return f.send("POST", "/me/profiles", f.bearer(profile), body);
    }

    private HttpResponse<String> changeDefault(Object target) throws Exception {
        return f.send("PUT", "/me/default-profile", f.bearer(me), "{\"profileId\":\"" + target + "\"}");
    }

    private HttpResponse<String> follow(UUID viewer, UUID target) throws Exception {
        return f.send("PUT", "/me/follows/" + target, f.bearer(viewer), null);
    }

    private HttpResponse<String> open() throws Exception {
        return patch("{\"visibility\":\"public\"}");
    }

    private static String rename(String username) {
        return "{\"username\":\"" + username + "\"}";
    }

    private JsonNode expect(HttpResponse<String> res, int status) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        f.assertNoStore(res);
        return f.body(res);
    }

    private Map<String, Object> row(UUID profile) {
        return jdbc.queryForMap("SELECT * FROM profiles WHERE id = ?", profile);
    }

    private void reserve(String username, Instant until) {
        jdbc.update("INSERT INTO profile_username_reservations (username, reserved_until) VALUES (?, ?)", username, SocialFixture.ts(until));
    }

    private Map<String, Instant> reservations() {
        return jdbc.query("SELECT username, reserved_until FROM profile_username_reservations",
                        (rs, i) -> Map.entry(rs.getString(1), rs.getTimestamp(2).toInstant()))
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private long pendingTo(UUID target) {
        return jdbc.queryForObject("SELECT count(*) FROM follow_requests WHERE target_profile_id = ? AND status = 'PENDING'", Long.class, target);
    }

    private List<UUID> defaults() {
        return jdbc.queryForList("SELECT id FROM profiles WHERE account_id = ? AND status = 'ACTIVE' AND is_default", UUID.class, account);
    }

    private long activeProfiles() {
        return jdbc.queryForObject("SELECT count(*) FROM profiles WHERE account_id = ? AND status = 'ACTIVE'", Long.class, account);
    }

    /** 쓰기가 건드리는 테이블 전체의 내용 */
    private List<String> snapshot() {
        List<String> rows = new ArrayList<>();
        for (String table : List.of("profiles", "profile_username_reservations", "follow_requests", "follows", "notifications", "media",
                "media_deletion_jobs")) {
            rows.addAll(jdbc.queryForList("SELECT '" + table + " ' || t::text FROM " + table + " t ORDER BY 1", String.class));
        }
        return rows;
    }

    private void unchanged(HttpResponse<String> res, int status, String code, List<String> before) {
        f.assertError(res, status, code);
        assertThat(snapshot()).as("실패한 요청은 DB를 바꾸지 않는다").isEqualTo(before);
    }

    @Nested
    @DisplayName("수정")
    class Update {

        @Test
        @DisplayName("보낸 필드를 정리해 한 번에 바꾸고 버전을 한 번만 올린 MyProfile을 돌려준다")
        void updatesAllFields() throws Exception {
            UUID photo = p.media(me);

            JsonNode body = expect(patch("{\"username\":\"New.Name_1\",\"nickname\":\"  e\\u0301 \",\"bio\":\" 첫 줄\\n둘째  줄 \",\"photoId\":\""
                    + photo + "\",\"visibility\":\"private\"}"), 200);

            assertThat(body.propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo", "bio", "visibility",
                    "canViewSavedPlaces", "canViewConnections", "followerCount", "followingCount", "version", "isDefault", "restricted");
            assertThat(body.get("username").asString()).isEqualTo("new.name_1");
            assertThat(body.get("nickname").asString()).isEqualTo("\u00e9");
            assertThat(body.get("bio").asString()).isEqualTo("첫 줄\n둘째  줄");
            assertThat(body.get("photo").get("id").asString()).isEqualTo(photo.toString());
            assertThat(body.get("visibility").asString()).isEqualTo("private");
            assertThat(body.get("version").asString()).isEqualTo("2");
            assertThat(body.get("isDefault").asBoolean()).isTrue();
            assertThat(row(me)).containsEntry("updated_at", Timestamp.from(LATER)).containsEntry("created_at", Timestamp.from(NOW));
        }

        @Test
        @DisplayName("생략한 필드는 유지하고, null이나 공백만 있는 닉네임과 소개는 지운다")
        void keepsOmittedAndClearsNull() throws Exception {
            jdbc.update("UPDATE profiles SET bio = '소개' WHERE id = ?", me);

            JsonNode cleared = expect(patch("{\"nickname\":null}"), 200);
            assertThat(cleared.get("version").asString()).isEqualTo("2");
            assertThat(cleared.get("nickname").isNull()).isTrue();
            assertThat(cleared.get("bio").asString()).isEqualTo("소개");
            assertThat(cleared.get("username").asString()).isEqualTo(username(me));

            JsonNode blank = expect(patch("{\"bio\":\" \\n \"}"), 200);
            assertThat(blank.get("bio").isNull()).isTrue();
            assertThat(blank.get("version").asString()).isEqualTo("3");
        }

        @Test
        @DisplayName("공개 설정만 바꾸면 내용 버전은 그대로다")
        void visibilityKeepsVersion() throws Exception {
            JsonNode body = expect(patch("{\"visibility\":\"private\"}"), 200);

            assertThat(body.get("visibility").asString()).isEqualTo("private");
            assertThat(body.get("version").asString()).isEqualTo("1");
            assertThat(row(me)).containsEntry("updated_at", Timestamp.from(LATER));
        }

        @Test
        @DisplayName("현재 값과 같은 값을 보내면(사용자명은 대문자여도) 아무것도 쓰지 않고 200이다")
        void sameValuesWriteNothing() throws Exception {
            UUID photo = p.media(me, "READY", null);
            p.profilePhoto(me, photo);
            List<String> before = snapshot();

            JsonNode body = expect(patch("{\"username\":\"" + username(me).toUpperCase() + "\",\"nickname\":\" 닉" + username(me)
                    + " \",\"bio\":\"\",\"photoId\":\"" + photo + "\",\"visibility\":\"public\"}"), 200);

            assertThat(body.get("version").asString()).isEqualTo("1");
            assertThat(snapshot()).isEqualTo(before);
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "[]", "{", "{}", "{\"unknown\":1}", "{\"nickname\":\"닉\",\"isDefault\":true}", "{\"username\":null}",
            "{\"username\":1}", "{\"visibility\":null}", "{\"visibility\":\"PUBLIC\"}", "{\"nickname\":1}", "{\"bio\":[]}", "{\"photoId\":\"1-1-1-1-1\"}",
            "{\"photoId\":1}", "{\"bio\":\"\\u0000\"}", "{\"nickname\":\"\\ud83d\"}", "{\"username\":\"admin\",\"bio\":1}"})
        @DisplayName("본문 형식이 틀리면 400 VALIDATION_FAILED다")
        void rejectsMalformedBody(String body) throws Exception {
            List<String> before = snapshot();

            unchanged(patch(body), 400, "VALIDATION_FAILED", before);
        }

        @ParameterizedTest
        @CsvSource({"nickname, 20", "bio, 200"})
        @DisplayName("닉네임은 20자, 소개는 200자까지고 이모지는 한 자로 센다")
        void lengthBoundary(String field, int max) throws Exception {
            String longest = "😀".repeat(max);

            assertThat(expect(patch("{\"" + field + "\":\"" + longest + "\"}"), 200).get(field).asString()).isEqualTo(longest);
            List<String> before = snapshot();
            unchanged(patch("{\"" + field + "\":\"" + longest + "a\"}"), 400, "VALIDATION_FAILED", before);
        }

        @Test
        @DisplayName("토큰이 없으면 본문이 틀려도 401이고, 현재 프로필이 삭제됐으면 409 PROFILE_UNAVAILABLE이다")
        void requiresMember() throws Exception {
            for (String[] target : new String[][] {{"PATCH", "/me/profile"}, {"POST", "/me/profiles"}, {"PUT", "/me/default-profile"}}) {
                f.assertError(f.send(target[0], target[1], null, "{}"), 401, "AUTHENTICATION_REQUIRED");
            }
            UUID second = f.profile(account, "PUBLIC");
            String deleted = f.bearer(second);
            f.deleteProfile(second);
            List<String> before = snapshot();
            unchanged(f.send("PATCH", "/me/profile", deleted, rename("other")), 409, "PROFILE_UNAVAILABLE", before);
            unchanged(f.send("POST", "/me/profiles", deleted, rename("other")), 409, "PROFILE_UNAVAILABLE", before);
            unchanged(f.send("PUT", "/me/default-profile", deleted, "{\"profileId\":\"" + me + "\"}"), 409, "PROFILE_UNAVAILABLE", before);
        }
    }

    @Nested
    @DisplayName("사용자명")
    class Usernames {

        @Test
        @DisplayName("바꾸면 이전 이름을 30일 예약하고, 남아 있던 만료 예약은 새 기한으로 덮어쓴다")
        void reservesPreviousName() throws Exception {
            UUID other = f.member();
            reserve(username(me), NOW.minusSeconds(1));

            assertThat(expect(patch(rename("next")), 200).get("version").asString()).isEqualTo("2");

            assertThat(reservations()).isEqualTo(Map.of(username(me), LATER.plus(Duration.ofDays(30))));
            List<String> before = snapshot();
            unchanged(patch(other, rename(username(me))), 409, "USERNAME_UNAVAILABLE", before);
            unchanged(patch(rename(username(me))), 409, "USERNAME_UNAVAILABLE", before);
        }

        @ParameterizedTest
        @CsvSource({"a..b, INVALID_FORMAT", "한글, INVALID_FORMAT", "Admin, RESERVED"})
        @DisplayName("형식이나 예약어에 어긋나면 수정과 추가 모두 400 USERNAME_INVALID와 필드 코드다")
        void rejectsInvalidName(String name, String fieldCode) throws Exception {
            List<String> before = snapshot();

            for (HttpResponse<String> res : List.of(patch(rename(name)), create(me, rename(name)))) {
                unchanged(res, 400, "USERNAME_INVALID", before);
                JsonNode error = f.body(res).get("fieldErrors").get(0);
                assertThat(error.get("field").asString()).isEqualTo("username");
                assertThat(error.get("code").asString()).isEqualTo(fieldCode);
            }
        }

        @Test
        @DisplayName("다른 프로필이 쓰거나 재사용 제한 중이면 수정과 추가 모두 409고, 제한이 끝나는 시각부터 쓸 수 있다")
        void rejectsUnavailableName() throws Exception {
            UUID other = f.member();
            reserve("held", LATER.plusMillis(1));
            reserve("expired1", LATER);
            reserve("expired2", LATER);
            List<String> before = snapshot();

            for (String name : List.of(username(other).toUpperCase(), "held")) {
                unchanged(patch(rename(name)), 409, "USERNAME_UNAVAILABLE", before);
                unchanged(create(me, rename(name)), 409, "USERNAME_UNAVAILABLE", before);
            }
            expect(patch(rename("expired1")), 200);
            expect(create(me, rename("expired2")), 201);
        }
    }

    @Nested
    @DisplayName("사진")
    class Photo {

        @Test
        @DisplayName("붙이면 미첨부 기한을 비우고, 바꾸거나 떼면 어디에도 연결이 남지 않은 사진만 삭제 작업에 올린다")
        void replacesPhoto() throws Exception {
            UUID first = p.media(me);
            UUID second = p.media(me);

            assertThat(expect(patch("{\"photoId\":\"" + first + "\"}"), 200).get("version").asString()).isEqualTo("2");
            assertThat(p.mediaRow(first)).containsEntry("status", "READY").containsEntry("unattached_expires_at", null);
            p.postPhoto(me, p.place("장소"), second);

            assertThat(expect(patch("{\"photoId\":\"" + second + "\"}"), 200).get("version").asString()).isEqualTo("3");
            assertThat(p.mediaRow(first)).containsEntry("status", "DELETING");
            assertThat(p.deletionJobs()).singleElement().satisfies(job -> assertThat(job).containsEntry("object_key", "media/" + first)
                    .containsEntry("owner_profile_id", me));

            JsonNode removed = expect(patch("{\"photoId\":null}"), 200);
            assertThat(removed.get("photo").isNull()).isTrue();
            assertThat(removed.get("version").asString()).isEqualTo("4");
            assertThat(p.mediaRow(second)).containsEntry("status", "READY");
            assertThat(p.deletionJobs()).hasSize(1);
        }

        @Test
        @DisplayName("없거나 남의 것이거나 실패한 이미지는 400, 준비 중이거나 삭제 중이거나 기한이 지난 이미지는 409 MEDIA_NOT_READY다")
        void rejectsUnusablePhoto() throws Exception {
            Instant tomorrow = NOW.plus(Duration.ofDays(1));
            List<UUID> invalid = List.of(UUID.randomUUID(), p.media(f.profile(account, "PUBLIC")), p.media(me, "FAILED", tomorrow));
            List<UUID> notReady = List.of(p.media(me, "PENDING", tomorrow), p.media(me, "DELETING", tomorrow), p.media(me, "READY", LATER));
            List<String> before = snapshot();

            for (UUID photo : invalid) {
                unchanged(patch("{\"nickname\":\"새\",\"photoId\":\"" + photo + "\"}"), 400, "VALIDATION_FAILED", before);
            }
            for (UUID photo : notReady) {
                unchanged(patch("{\"nickname\":\"새\",\"photoId\":\"" + photo + "\"}"), 409, "MEDIA_NOT_READY", before);
            }
        }

        @Test
        @DisplayName("사진과 사용자명이 함께 거절되면 사진 오류를 먼저 돌려준다")
        void reportsPhotoBeforeUsername() throws Exception {
            String taken = SocialFixture.username(f.member());
            UUID pending = p.media(me, "PENDING", NOW.plus(Duration.ofDays(1)));
            List<String> before = snapshot();

            unchanged(patch("{\"username\":\"" + taken + "\",\"photoId\":\"" + UUID.randomUUID() + "\"}"), 400, "VALIDATION_FAILED", before);
            unchanged(patch("{\"username\":\"" + taken + "\",\"photoId\":\"" + pending + "\"}"), 409, "MEDIA_NOT_READY", before);
        }
    }

    @Nested
    @DisplayName("공개 전환")
    class Opening {

        @BeforeEach
        void setPrivate() {
            f.setVisibility(me, "PRIVATE");
        }

        @Test
        @DisplayName("받은 대기 요청을 요청자의 탈퇴 예약, 노출 제한과 관계없이 모두 승인하고 요청자마다 승인 알림 하나만 만든다")
        void approvesAllPending() throws Exception {
            UUID restricted = f.member();
            f.restrict(restricted, null);
            List<UUID> requesters = List.of(f.member(), f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC"), restricted);
            List<UUID> requests = requesters.stream().map(requester -> f.request(requester, me, "PENDING")).toList();

            JsonNode body = expect(open(), 200);

            assertThat(body.get("version").asString()).isEqualTo("1");
            assertThat(body.get("followerCount").asInt()).as("볼 수 없는 요청자는 수에서 빠진다").isEqualTo(1);
            for (int i = 0; i < requesters.size(); i++) {
                assertThat(f.requestRow(requests.get(i))).containsEntry("status", "APPROVED").containsEntry("resolved_at", Timestamp.from(LATER));
                assertThat(f.followRow(requesters.get(i), me)).containsEntry("created_at", Timestamp.from(LATER)).containsEntry("close_friend_at", null);
                UUID request = requests.get(i);
                assertThat(f.notificationsOf(requesters.get(i))).singleElement().satisfies(n -> assertThat(n)
                        .containsEntry("kind", "FOLLOW_REQUEST_APPROVED").containsEntry("actor_profile_id", me)
                        .containsEntry("follow_request_id", request).containsEntry("created_at", Timestamp.from(LATER)).containsEntry("read_at", null));
            }
            assertThat(f.notificationsOf(me)).as("새 팔로워 알림은 만들지 않는다").isEmpty();
        }

        @Test
        @DisplayName("끝난 요청, 내가 보낸 요청, 남이 받은 요청, 차단 관계의 요청은 건드리지 않고 이미 있던 팔로우는 그대로 둔다")
        void touchesOnlyReceivedPending() throws Exception {
            UUID a = f.member();
            UUID b = f.member();
            UUID other = f.privateMember();
            List<UUID> untouched = new ArrayList<>(List.of(f.request(a, me, "REJECTED"), f.request(b, me, "CANCELED"), f.request(me, other, "PENDING"),
                    f.request(a, other, "PENDING")));
            for (UUID[] block : new UUID[][] {{f.member(), me}, {me, f.member()}}) {
                f.block(block[0], block[1]);
                untouched.add(f.request(block[0].equals(me) ? block[1] : block[0], me, "PENDING"));
            }
            List<Map<String, Object>> before = untouched.stream().map(f::requestRow).toList();
            UUID friend = f.member();
            f.follow(friend, me, true);
            f.request(friend, me, "PENDING");
            Map<String, Object> existing = f.followRow(friend, me);

            expect(open(), 200);

            assertThat(untouched.stream().map(f::requestRow).toList()).isEqualTo(before);
            assertThat(f.followRow(friend, me)).isEqualTo(existing);
            assertThat(f.allNotifications()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM follows", Long.class)).isEqualTo(1);
        }

        @Test
        @DisplayName("비공개인 채로 다른 값을 고치거나 공개에서 비공개로 바꾸면 요청과 팔로워를 건드리지 않는다")
        void approvesOnlyWhenOpened() throws Exception {
            UUID request = f.request(f.member(), me, "PENDING");
            UUID follower = f.member();
            f.follow(follower, me, false);

            expect(patch("{\"nickname\":\"새\",\"visibility\":\"private\"}"), 200);
            assertThat(f.requestRow(request)).containsEntry("status", "PENDING");

            f.setVisibility(me, "PUBLIC");
            expect(patch("{\"visibility\":\"private\"}"), 200);
            assertThat(f.requestRow(request)).containsEntry("status", "PENDING");
            assertThat(f.following(follower, me)).isTrue();
        }

        @Test
        @DisplayName("함께 보낸 사용자명이나 사진이 거절되면 승인도 되돌린다")
        void rollsBackApproval() throws Exception {
            UUID other = f.member();
            f.request(other, me, "PENDING");
            List<String> before = snapshot();

            unchanged(patch("{\"visibility\":\"public\",\"username\":\"" + username(other) + "\"}"), 409, "USERNAME_UNAVAILABLE", before);
            unchanged(patch("{\"visibility\":\"public\",\"photoId\":\"" + UUID.randomUUID() + "\"}"), 400, "VALIDATION_FAILED", before);
        }
    }

    @Nested
    @DisplayName("추가")
    class Create {

        @Test
        @DisplayName("공개 프로필을 만들어 201로 돌려주고 현재 프로필과 기본 프로필은 그대로 둔다")
        void createsProfile() throws Exception {
            Map<String, Object> before = row(me);

            JsonNode body = expect(create(me, "{\"username\":\"Second\",\"nickname\":\" 둘째 \",\"bio\":\"소개\",\"visibility\":\"private\"}"), 201);

            UUID created = UUID.fromString(body.get("id").asString());
            assertThat(body.get("username").asString()).isEqualTo("second");
            assertThat(body.get("nickname").asString()).isEqualTo("둘째");
            assertThat(body.get("bio").asString()).isEqualTo("소개");
            assertThat(body.get("photo").isNull()).isTrue();
            assertThat(body.get("visibility").asString()).as("정하지 않은 필드는 무시한다").isEqualTo("public");
            assertThat(body.get("version").asString()).isEqualTo("1");
            assertThat(body.get("isDefault").asBoolean()).isFalse();
            assertThat(row(created)).containsEntry("account_id", account).containsEntry("status", "ACTIVE")
                    .containsEntry("created_at", Timestamp.from(LATER)).containsEntry("updated_at", Timestamp.from(LATER));
            assertThat(row(me)).isEqualTo(before);
            assertThat(reservations()).isEmpty();
        }

        @Test
        @DisplayName("비공개와 노출 제한을 포함해 활성 5개면 사용자명과 관계없이 409 PROFILE_LIMIT_REACHED고, 삭제된 프로필은 세지 않는다")
        void limitsActiveProfiles() throws Exception {
            f.deleteProfile(f.profile(account, "PUBLIC"));
            f.profile(account, "PRIVATE");
            f.restrict(f.profile(account, "PUBLIC"), null);
            f.profile(account, "PUBLIC");
            expect(create(me, rename("fifth")), 201);
            List<String> before = snapshot();

            unchanged(create(me, rename("sixth")), 409, "PROFILE_LIMIT_REACHED", before);
            unchanged(create(me, rename("fifth")), 409, "PROFILE_LIMIT_REACHED", before);
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "[]", "{}", "{\"username\":null}", "{\"username\":\"ok\",\"nickname\":\"aaaaaaaaaaaaaaaaaaaaa\"}",
            "{\"username\":\"ok\",\"bio\":1}"})
        @DisplayName("본문 형식이 틀리면 400 VALIDATION_FAILED다")
        void rejectsMalformedBody(String body) throws Exception {
            List<String> before = snapshot();

            unchanged(create(me, body), 400, "VALIDATION_FAILED", before);
        }
    }

    @Nested
    @DisplayName("기본 지정")
    class ChangeDefault {

        @Test
        @DisplayName("기본 프로필을 옮기고 204다. 버전은 그대로고, 이미 기본이면 아무것도 쓰지 않는다")
        void movesDefault() throws Exception {
            UUID second = f.profile(account, "PRIVATE");

            HttpResponse<String> res = changeDefault(second);

            assertThat(res.statusCode()).isEqualTo(204);
            assertThat(res.body()).isEmpty();
            f.assertNoStore(res);
            assertThat(defaults()).containsExactly(second);
            assertThat(row(second)).containsEntry("content_version", 1L).containsEntry("updated_at", Timestamp.from(LATER));
            List<String> before = snapshot();
            clock.set(LATER.plusSeconds(1));
            assertThat(changeDefault(second).statusCode()).isEqualTo(204);
            assertThat(snapshot()).isEqualTo(before);
        }

        @Test
        @DisplayName("없거나 다른 계정의 프로필(삭제됐어도)은 404, 내 계정의 삭제된 프로필은 409 PROFILE_UNAVAILABLE이다")
        void rejectsOthersAndDeleted() throws Exception {
            UUID foreignDeleted = f.member();
            f.deleteProfile(foreignDeleted);
            UUID deleted = f.profile(account, "PUBLIC");
            f.deleteProfile(deleted);
            UUID foreign = f.member();
            List<String> before = snapshot();

            for (UUID target : List.of(UUID.randomUUID(), foreign, foreignDeleted)) {
                unchanged(changeDefault(target), 404, "NOT_FOUND", before);
            }
            unchanged(changeDefault(deleted), 409, "PROFILE_UNAVAILABLE", before);
            unchanged(changeDefault("not-a-uuid"), 400, "VALIDATION_FAILED", before);
            unchanged(f.send("PUT", "/me/default-profile", f.bearer(me), "{}"), 400, "VALIDATION_FAILED", before);
        }
    }

    @Nested
    @DisplayName("동시 요청과 잠금")
    class Concurrency {

        /** 가설: 계정 행을 잠그지 않고 세면 동시에 온 요청이 모두 3개로 보고 5개를 넘긴다. */
        @Test
        @DisplayName("활성 3개에서 8건을 동시에 만들면 2건만 201이고 나머지는 409 PROFILE_LIMIT_REACHED다")
        void concurrentCreatesKeepLimit() throws Exception {
            f.profile(account, "PUBLIC");
            f.profile(account, "PUBLIC");

            List<HttpResponse<String>> responses = concurrently(IntStream.range(0, 8)
                    .<Callable<HttpResponse<String>>>mapToObj(i -> () -> create(me, rename("new" + i))).toList());

            assertThat(responses).filteredOn(res -> res.statusCode() == 201).hasSize(2);
            assertThat(responses).filteredOn(res -> res.statusCode() != 201).allSatisfy(res -> f.assertError(res, 409, "PROFILE_LIMIT_REACHED"));
            assertThat(activeProfiles()).isEqualTo(5);
        }

        /** 가설: 고유 제약 위반을 바꾸지 않으면 확인을 함께 통과한 요청이 500으로 나간다. */
        @Test
        @DisplayName("여러 계정이 같은 사용자명으로 동시에 바꾸고 만들면 하나만 성공하고 나머지는 409 USERNAME_UNAVAILABLE이다")
        void concurrentSameUsername() throws Exception {
            for (int round = 0; round < 5; round++) {
                String name = "same" + round;
                List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    UUID updater = f.member();
                    UUID creator = f.member();
                    calls.add(() -> patch(updater, rename(name)));
                    calls.add(() -> create(creator, rename(name)));
                }

                List<HttpResponse<String>> responses = concurrently(calls);

                assertThat(responses).filteredOn(res -> res.statusCode() < 300).hasSize(1);
                assertThat(responses).filteredOn(res -> res.statusCode() >= 300).allSatisfy(res -> f.assertError(res, 409, "USERNAME_UNAVAILABLE"));
            }
        }

        @Test
        @DisplayName("확인을 통과한 뒤 다른 트랜잭션이 같은 이름을 커밋하면 수정과 추가 모두 500이 아니라 409다")
        void usernameTakenWhileWaiting() throws Exception {
            UUID other = f.member();
            int i = 0;
            for (Callable<HttpResponse<String>> call : List.<Callable<HttpResponse<String>>>of(() -> patch(rename("race0")), () -> create(me, rename("race1")))) {
                HttpResponse<String> res = whileHolding(take("race" + i++, other), call, held -> { });

                f.assertError(res, 409, "USERNAME_UNAVAILABLE");
            }
            assertThat(activeProfiles()).isEqualTo(1);
            assertThat(reservations()).isEmpty();
        }

        /** 가설: 쓰기 전에만 확인하면, 확인한 뒤 다른 프로필이 썼다가 돌려준 이름을 예약 기간에 쓰게 된다. */
        @Test
        @DisplayName("기다리는 사이 다른 트랜잭션이 그 이름을 썼다가 예약하고 돌려주면 409다")
        void usernameReservedWhileWaiting() throws Exception {
            UUID other = f.member();
            List<String> before = snapshot();

            HttpResponse<String> res = whileHolding(take("brief", other), () -> patch(rename("brief")),
                    held -> held.executeUpdate("WITH r AS (INSERT INTO profile_username_reservations VALUES ('brief', '2027-01-10T00:00:00Z')) "
                            + take(username(other), other)));

            f.assertError(res, 409, "USERNAME_UNAVAILABLE");
            assertThat(reservations()).containsOnlyKeys("brief");
            assertThat(snapshot()).containsAll(before);
        }

        /** 가설: 쓰기 전에 확인하지 않으면 각자 자기 이름을 비운 채 상대를 기다려 교착(500)이 난다. */
        @Test
        @DisplayName("두 프로필이 서로의 이름으로 동시에 바꿔도 교착 없이 모두 409다")
        void swappingUsernames() throws Exception {
            UUID other = f.member();

            for (int round = 0; round < 15; round++) {
                assertThat(concurrently(List.of(() -> patch(rename(username(other))), () -> patch(other, rename(username(me))))))
                        .allSatisfy(res -> f.assertError(res, 409, "USERNAME_UNAVAILABLE"));
            }
        }

        /** 가설: 공개로 바꾸는 쪽이 프로필을 잠그지 않으면, 먼저 시작한 팔로우 요청이 승인 뒤에 들어와 공개 프로필에 대기 요청으로 남는다. */
        @Test
        @DisplayName("팔로우 요청이 프로필을 잠근 동안 공개로 바꾸면 기다렸다가 그 요청까지 승인한다")
        void openingWaitsForFollowRequest() throws Exception {
            f.setVisibility(me, "PRIVATE");
            UUID requester = f.member();

            expect(whileHolding("SELECT id FROM profiles WHERE id = '" + me + "' FOR NO KEY UPDATE", () -> open(),
                    held -> held.executeUpdate("INSERT INTO follow_requests (id, requester_profile_id, target_profile_id, status, created_at) VALUES (uuidv7(), '" + requester
                            + "', '" + me + "', 'PENDING', now())")), 200);

            assertThat(f.requests(requester, me, "APPROVED")).isEqualTo(1);
            assertThat(f.following(requester, me)).isTrue();
        }

        @Test
        @DisplayName("공개로 바꾸는 중에 온 팔로우는 기다렸다가 대기 요청이 아니라 바로 팔로우가 된다")
        void followWaitsForOpening() throws Exception {
            f.setVisibility(me, "PRIVATE");
            UUID pending = f.request(f.member(), me, "PENDING");
            UUID follower = f.member();
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                List<Future<HttpResponse<String>>> opening = new ArrayList<>();
                // 요청 행을 잡아 공개 전환을 승인 단계에서 멈춰 세운다. 이때 공개 전환은 프로필 행을 잠그고 있다.
                HttpResponse<String> followed = whileHolding("SELECT id FROM follow_requests WHERE id = '" + pending + "' FOR UPDATE", () -> {
                    opening.add(pool.submit(() -> open()));
                    Thread.sleep(700);
                    return follow(follower, me);
                }, held -> { });

                expect(opening.getFirst().get(30, TimeUnit.SECONDS), 200);
                expect(followed, 200);
            } finally {
                pool.shutdownNow();
            }
            assertThat(pendingTo(me)).isZero();
            assertThat(f.following(follower, me)).isTrue();
            assertThat(f.notificationsOf(me)).extracting(n -> n.get("kind")).containsExactly("FOLLOWER_ADDED");
        }

        /** 교착이나 순서에 따른 빈틈이 있으면 500이나 남은 대기 요청, 차단 뒤의 팔로우로 드러난다. */
        @Test
        @DisplayName("공개 전환, 팔로우 요청, 요청 취소, 차단이 동시에 겹쳐도 오류 없이 대기 요청과 차단 관계의 팔로우가 남지 않는다")
        void openingWithFollowsAndBlocks() throws Exception {
            for (int round = 0; round < 15; round++) {
                f.setVisibility(me, "PRIVATE");
                UUID follower = f.member();
                UUID canceler = f.member();
                UUID request = f.request(canceler, me, "PENDING");
                UUID blocker = f.member();
                UUID blocked = f.member();
                f.request(blocker, me, "PENDING");
                f.request(blocked, me, "PENDING");

                List<HttpResponse<String>> responses = concurrently(List.of(() -> open(), () -> follow(follower, me),
                        () -> f.send("POST", "/me/follow-requests/" + request + "/decisions", f.bearer(canceler), "{\"decision\":\"cancel\"}"),
                        () -> f.send("PUT", "/me/blocks/" + me, f.bearer(blocker), null),
                        () -> f.send("PUT", "/me/blocks/" + blocked, f.bearer(me), null)));

                boolean canceled = responses.get(2).statusCode() == 200;
                assertThat(responses.stream().map(HttpResponse::statusCode).toList()).containsExactly(200, 200, canceled ? 200 : 409, 204, 204);
                assertThat(pendingTo(me)).isZero();
                assertThat(f.following(follower, me)).isTrue();
                assertThat(f.following(canceler, me)).isEqualTo(!canceled);
                assertThat(f.following(blocker, me) || f.following(blocked, me)).isFalse();
            }
        }

        /** 가설: 기본 지정이 두 프로필을 ID 순서로 잠그지 않으면 내 프로필끼리의 팔로우(lockPair)와 교착된다. */
        @Test
        @DisplayName("내 프로필끼리 팔로우하면서 기본 프로필을 번갈아 바꿔도 오류가 없고 기본 프로필은 하나다")
        void changingDefaultWhileFollowing() throws Exception {
            UUID second = f.profile(account, "PUBLIC");

            for (int round = 0; round < 15; round++) {
                List<HttpResponse<String>> responses = concurrently(List.of(() -> changeDefault(second), () -> changeDefault(me),
                        () -> follow(me, second), () -> follow(second, me)));

                assertThat(responses.stream().map(HttpResponse::statusCode).toList()).containsExactly(204, 204, 200, 200);
                assertThat(defaults()).hasSize(1);
            }
        }

        @Test
        @DisplayName("계정 잠금을 기다리는 사이 계정이 파기 중이 되면 세 쓰기 모두 401 SESSION_UNAVAILABLE이고 아무것도 쓰지 않는다")
        void accountLeftWhileWaiting() throws Exception {
            UUID second = f.profile(account, "PUBLIC");
            List<String> before = snapshot();

            for (Callable<HttpResponse<String>> call : List.<Callable<HttpResponse<String>>>of(() -> patch(rename("never")),
                    () -> create(me, rename("never")), () -> changeDefault(second))) {
                HttpResponse<String> res = whileHolding("SELECT id FROM accounts WHERE id = '" + account + "' FOR UPDATE", call,
                        held -> held.executeUpdate("UPDATE accounts SET status = 'PURGING', withdrawal_requested_at = now(), purge_after = now() "
                                + "WHERE id = '" + account + "'"));

                unchanged(res, 401, "SESSION_UNAVAILABLE", before);
                jdbc.update("UPDATE accounts SET status = 'ACTIVE', withdrawal_requested_at = NULL, purge_after = NULL WHERE id = ?", account);
            }
        }

        @Test
        @DisplayName("이미지 잠금을 기다린 수정의 사용자명 예약은 이름을 돌려준 시각부터 30일이다")
        void reservationCountsFromRelease() throws Exception {
            UUID photo = p.media(me);
            Instant released = LATER.plusSeconds(10);

            expect(whileHolding("SELECT id FROM media WHERE id = '" + photo + "' FOR UPDATE",
                    () -> patch("{\"username\":\"next\",\"photoId\":\"" + photo + "\"}"), held -> clock.set(released)), 200);

            assertThat(reservations()).isEqualTo(Map.of(username(me), released.plus(Duration.ofDays(30))));
        }

        private static String take(String username, UUID profile) {
            return "UPDATE profiles SET username = '" + username + "' WHERE id = '" + profile + "'";
        }

        private interface Change {
            void apply(Statement held) throws Exception;
        }

        /** 다른 트랜잭션에서 sql을 실행한 채 요청을 보내 기다리게 하고, 같은 트랜잭션에서 change를 하고 커밋한 뒤 응답을 돌려준다. */
        private HttpResponse<String> whileHolding(String sql, Callable<HttpResponse<String>> call, Change change) throws Exception {
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try (Connection other = Objects.requireNonNull(PostgresTestDatabase.migrateJdbc().getDataSource()).getConnection();
                    Statement statement = other.createStatement()) {
                other.setAutoCommit(false);
                statement.execute(sql);
                Future<HttpResponse<String>> waiting = pool.submit(call);
                assertThatThrownBy(() -> waiting.get(2, TimeUnit.SECONDS)).as("잠금을 기다려야 한다").isInstanceOf(TimeoutException.class);
                change.apply(statement);
                other.commit();
                return waiting.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }

        private List<HttpResponse<String>> concurrently(List<Callable<HttpResponse<String>>> calls) throws Exception {
            CyclicBarrier start = new CyclicBarrier(calls.size());
            try (ExecutorService pool = Executors.newFixedThreadPool(calls.size())) {
                List<HttpResponse<String>> responses = new ArrayList<>();
                for (Future<HttpResponse<String>> future : pool.invokeAll(calls.stream().<Callable<HttpResponse<String>>>map(call -> () -> {
                    start.await(5, TimeUnit.SECONDS);
                    return call.call();
                }).toList(), 60, TimeUnit.SECONDS)) {
                    responses.add(future.get());
                }
                return responses;
            }
        }
    }
}
