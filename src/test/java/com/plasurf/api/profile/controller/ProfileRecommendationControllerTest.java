package com.plasurf.api.profile.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 추천 프로필 API를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs 86f059e(PR 14) design/api/profiles.md "추천 프로필 조회", "프로필 응답 형식"(ProfileView),
 *       policies/product-policy.md "프로필 기본 정보와 관계 목록", "저장 수와 관계 수", "삭제·차단·노출 제한",
 *       design/api/openapi/member/profiles.yaml listRecommendedProfiles, ProfileRecommendationPage, ProfileView, common.yaml InvalidPage
 *
 * 말: "친구(F)"는 내가 팔로우하는 중간 프로필, "후보(P)"는 친구가 팔로우하는 프로필이다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("추천 프로필 API")
class ProfileRecommendationControllerTest {

    static final Instant NOW = FixedTestClock.NOW;
    private static final String PATH = "/api/v1/discovery/profiles";
    private static final String ROUTE = "GET /discovery/profiles";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    private UUID meAccount;
    private UUID me;
    private UUID admin;

    @BeforeEach
    void setUp() {
        clear();
        meAccount = insertAccount("ACTIVE");
        me = insertProfile(UUID.randomUUID(), meAccount, true, "PUBLIC");
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("후보가 없으면 200, items는 빈 배열, nextCursor는 null이고 캐시 금지 헤더가 붙는다")
    void emptyList() throws Exception {
        friend();
        UUID stranger = activeProfile("PUBLIC");
        follow(stranger, activeProfile("PUBLIC"));

        HttpResponse<String> res = get(bearer(me), "");

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        JsonNode body = json.readTree(res.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
        assertThat(body.get("items").isArray()).isTrue();
        assertThat(body.get("items").size()).isZero();
        assertThat(body.get("nextCursor").isNull()).isTrue();
    }

    /** 같은 수의 후보는 고정 UUID를 작은 것부터 넣어 정렬 없이 우연히 맞지 않게 한다. */
    @Test
    @DisplayName("겹지인 수 내림차순, 같으면 프로필 ID 내림차순이고 reason은 '내가 팔로우하는 {n}명이 팔로우'다")
    void ordersByMutualCountThenId() throws Exception {
        UUID f1 = friend();
        UUID f2 = friend();
        UUID f3 = friend();
        UUID one = candidate(id(1), "PUBLIC", f2);
        UUID twoLow = candidate(id(2), "PUBLIC", f1, f2);
        UUID three = candidate(id(3), "PUBLIC", f1, f2, f3);
        UUID twoHigh = candidate(id(5), "PUBLIC", f1, f3);

        JsonNode items = json.readTree(get(bearer(me), "").body()).get("items");

        assertThat(ids(items)).containsExactly(three, twoHigh, twoLow, one);
        assertThat(reasons(items)).containsExactly("내가 팔로우하는 3명이 팔로우", "내가 팔로우하는 2명이 팔로우",
                "내가 팔로우하는 2명이 팔로우", "내가 팔로우하는 1명이 팔로우");
    }

    @Test
    @DisplayName("limit 2로 끝까지 넘기면 같은 수의 후보가 페이지 경계에 걸쳐도 중복과 누락 없이 모두 나오고, 마지막 nextCursor는 null이다")
    void pagesThroughWithoutGapsOrDuplicates() throws Exception {
        UUID f1 = friend();
        UUID f2 = friend();
        List<UUID> expected = List.of(
                candidate(id(4), "PUBLIC", f1, f2),
                candidate(id(9), "PRIVATE", f1),
                candidate(id(7), "PUBLIC", f2),
                candidate(id(3), "PUBLIC", f1),
                candidate(id(1), "PRIVATE", f2));

        List<UUID> seen = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        String cursor = null;
        do {
            JsonNode body = json.readTree(get(bearer(me), "limit=2" + (cursor == null ? "" : "&cursor=" + cursor)).body());
            sizes.add(body.get("items").size());
            seen.addAll(ids(body.get("items")));
            cursor = body.get("nextCursor").isNull() ? null : body.get("nextCursor").asString();
        } while (cursor != null && sizes.size() < 10);

        assertThat(sizes).containsExactly(2, 2, 1);
        assertThat(seen).containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("limit은 기본 20이고 정확히 limit건이면 nextCursor는 null이다")
    void limitDefaultAndExact() throws Exception {
        UUID f = friend();
        for (int i = 0; i < 21; i++) {
            candidate(UUID.randomUUID(), "PUBLIC", f);
        }

        JsonNode byDefault = json.readTree(get(bearer(me), "").body());
        JsonNode exact = json.readTree(get(bearer(me), "limit=21").body());

        assertThat(byDefault.get("items").size()).isEqualTo(20);
        assertThat(byDefault.get("nextCursor").isNull()).isFalse();
        assertThat(exact.get("items").size()).isEqualTo(21);
        assertThat(exact.get("nextCursor").isNull()).isTrue();
    }

    @Test
    @DisplayName("limit이 0, 101, 정수가 아니거나 비어 있으면 400 VALIDATION_FAILED")
    void rejectsInvalidLimit() throws Exception {
        for (String query : List.of("limit=0", "limit=101", "limit=abc", "limit=1.5", "limit=")) {
            assertError(get(bearer(me), query), 400, "VALIDATION_FAILED");
        }
    }

    /** 근거: profiles.md "추천 프로필 조회" 두 번째 처리 조건 */
    @Nested
    @DisplayName("후보에서 빼는 프로필")
    class Exclusions {

        @Test
        @DisplayName("친구가 나를 팔로우해도 나는 후보가 아니다")
        void self() throws Exception {
            UUID f = friend();
            follow(f, me);
            UUID other = candidate(UUID.randomUUID(), "PUBLIC", f);

            assertThat(recommended()).containsExactly(other);
        }

        @Test
        @DisplayName("같은 계정의 다른 프로필은 후보가 아니다")
        void siblingProfile() throws Exception {
            UUID f = friend();
            UUID sibling = insertProfile(UUID.randomUUID(), meAccount, false, "PUBLIC");
            follow(f, sibling);
            UUID other = candidate(UUID.randomUUID(), "PUBLIC", f);

            assertThat(recommended()).containsExactly(other);
        }

        @Test
        @DisplayName("이미 팔로우하는 프로필은 다른 친구가 팔로우해도 후보가 아니다")
        void alreadyFollowing() throws Exception {
            UUID f1 = friend();
            UUID f2 = friend();
            follow(f1, f2);
            UUID other = candidate(UUID.randomUUID(), "PUBLIC", f1);

            assertThat(recommended()).containsExactly(other);
        }

        /** 끝난 요청(승인, 거절, 취소)과 상대가 나에게 보낸 대기 요청은 빼는 근거가 아니다. */
        @Test
        @DisplayName("내가 보낸 대기 중 팔로우 요청의 대상만 빠지고, 끝난 요청의 대상과 나에게 요청을 보낸 프로필은 남는다")
        void pendingRequestTarget() throws Exception {
            UUID f = friend();
            UUID pending = candidate(id(1), "PRIVATE", f);
            request(me, pending, "PENDING");
            UUID rejected = candidate(id(2), "PRIVATE", f);
            request(me, rejected, "REJECTED");
            UUID canceled = candidate(id(3), "PRIVATE", f);
            request(me, canceled, "CANCELED");
            UUID requestedMe = candidate(id(4), "PUBLIC", f);
            request(requestedMe, me, "PENDING");

            assertThat(recommended()).containsExactly(requestedMe, canceled, rejected);
        }

        @Test
        @DisplayName("어느 방향이든 차단 관계인 프로필은 빠진다")
        void blockedEitherWay() throws Exception {
            UUID f = friend();
            UUID iBlocked = candidate(UUID.randomUUID(), "PUBLIC", f);
            block(me, iBlocked);
            UUID blockedMe = candidate(UUID.randomUUID(), "PUBLIC", f);
            block(blockedMe, me);
            UUID other = candidate(UUID.randomUUID(), "PUBLIC", f);

            assertThat(recommended()).containsExactly(other);
        }

        @Test
        @DisplayName("삭제된 프로필과 탈퇴 예약 계정의 프로필은 빠진다")
        void inactive() throws Exception {
            UUID f = friend();
            UUID deleted = candidate(UUID.randomUUID(), "PUBLIC", f);
            delete(deleted);
            UUID withdrawing = insertProfile(UUID.randomUUID(), insertAccount("WITHDRAWAL_PENDING"), true, "PUBLIC");
            follow(f, withdrawing);
            UUID other = candidate(UUID.randomUUID(), "PUBLIC", f);

            assertThat(recommended()).containsExactly(other);
        }

        @Test
        @DisplayName("진행 중인 노출 제한이 있는 프로필은 빠지고, 끝난 제한은 막지 않는다")
        void restricted() throws Exception {
            UUID f = friend();
            UUID restricted = candidate(id(1), "PUBLIC", f);
            restrict(restricted, null);
            UUID released = candidate(id(2), "PUBLIC", f);
            restrict(released, NOW.minus(Duration.ofDays(1)));

            assertThat(recommended()).containsExactly(released);
        }

        @Test
        @DisplayName("비공개 프로필은 후보에 들어간다")
        void privateIncluded() throws Exception {
            UUID f = friend();
            UUID hidden = candidate(UUID.randomUUID(), "PRIVATE", f);

            assertThat(recommended()).containsExactly(hidden);
        }
    }

    /** 근거: profiles.md "추천 프로필 조회" 첫 처리 조건 "지금 볼 수 있는 프로필이 팔로우하는 프로필", VisibleProfileSql.visibleTo */
    @Nested
    @DisplayName("겹지인으로 세는 친구")
    class Intermediates {

        /** 차단을 기록하면 팔로우가 정리되지만(data-model profile_blocks), 남은 팔로우 행이 있어도 차단이 막는지 본다. */
        @Test
        @DisplayName("내가 차단한 친구, 나를 차단한 친구, 비활성 친구, 노출 제한 중인 친구는 세지 않고, 그들만 팔로우하는 프로필은 후보가 아니다")
        void countsOnlyVisibleFriends() throws Exception {
            UUID visible = friend();
            UUID iBlocked = friend();
            block(me, iBlocked);
            UUID blockedMe = friend();
            block(blockedMe, me);
            UUID deleted = friend();
            UUID withdrawing = insertProfile(UUID.randomUUID(), insertAccount("WITHDRAWAL_PENDING"), true, "PUBLIC");
            follow(me, withdrawing);
            UUID restricted = friend();
            restrict(restricted, null);
            UUID shared = candidate(id(1), "PUBLIC", visible, iBlocked, blockedMe, deleted, withdrawing, restricted);
            for (UUID hiddenFriend : List.of(iBlocked, blockedMe, deleted, withdrawing, restricted)) {
                candidate(UUID.randomUUID(), "PUBLIC", hiddenFriend);
            }
            delete(deleted);

            JsonNode items = json.readTree(get(bearer(me), "").body()).get("items");

            assertThat(ids(items)).containsExactly(shared);
            assertThat(reasons(items)).containsExactly("내가 팔로우하는 1명이 팔로우");
        }

        @Test
        @DisplayName("노출 제한이 끝난 친구는 다시 센다")
        void countsReleasedFriend() throws Exception {
            UUID f1 = friend();
            UUID f2 = friend();
            restrict(f2, NOW.minus(Duration.ofDays(1)));
            candidate(UUID.randomUUID(), "PUBLIC", f1, f2);

            assertThat(reasons(json.readTree(get(bearer(me), "").body()).get("items"))).containsExactly("내가 팔로우하는 2명이 팔로우");
        }
    }

    /** 근거: profiles.md "프로필 응답 형식" ProfileView, product-policy "프로필 기본 정보와 관계 목록", "저장 수와 관계 수" */
    @Nested
    @DisplayName("ProfileView")
    class View {

        @Test
        @DisplayName("공개 후보: 항목은 { profile, reason }, ProfileView는 열한 필드이고 두 canView는 true, version은 null이다")
        void publicCandidateShape() throws Exception {
            UUID f = friend();
            UUID p = candidate(UUID.randomUUID(), "PUBLIC", f);
            UUID photo = insertMedia(p);
            jdbc.update("UPDATE profiles SET nickname = '후보', bio = '소개', photo_media_id = ? WHERE id = ?", photo, p);

            JsonNode item = json.readTree(get(bearer(me), "").body()).get("items").get(0);

            assertThat(item.propertyNames()).containsExactlyInAnyOrder("profile", "reason");
            JsonNode view = item.get("profile");
            assertThat(view.propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo", "bio", "visibility",
                    "canViewSavedPlaces", "canViewConnections", "followerCount", "followingCount", "version");
            assertThat(view.get("id").asString()).isEqualTo(p.toString());
            assertThat(view.get("username").asString()).isEqualTo(username(p));
            assertThat(view.get("nickname").asString()).isEqualTo("후보");
            assertThat(view.get("bio").asString()).isEqualTo("소개");
            assertThat(view.get("photo").propertyNames()).containsExactlyInAnyOrder("id", "accessPath");
            assertThat(view.get("photo").get("id").asString()).isEqualTo(photo.toString());
            assertThat(view.get("photo").get("accessPath").asString()).isEqualTo("/profiles/" + p + "/photo/" + photo);
            assertThat(view.get("visibility").asString()).isEqualTo("public");
            assertThat(view.get("canViewSavedPlaces").asBoolean()).isTrue();
            assertThat(view.get("canViewConnections").asBoolean()).isTrue();
            assertThat(view.get("followerCount").isIntegralNumber()).isTrue();
            assertThat(view.get("followerCount").asLong()).isEqualTo(1);
            assertThat(view.get("followingCount").asLong()).isZero();
            assertThat(view.get("version").isNull()).isTrue();
        }

        @Test
        @DisplayName("비공개 후보: visibility는 private, 두 canView는 false, 관계 수는 null이다. 닉네임, 소개, 사진이 없으면 null이다")
        void privateCandidate() throws Exception {
            UUID f = friend();
            UUID p = candidate(UUID.randomUUID(), "PRIVATE", f);
            follow(p, f);

            JsonNode view = json.readTree(get(bearer(me), "").body()).get("items").get(0).get("profile");

            assertThat(view.get("visibility").asString()).isEqualTo("private");
            assertThat(view.get("canViewSavedPlaces").asBoolean()).isFalse();
            assertThat(view.get("canViewConnections").asBoolean()).isFalse();
            assertThat(view.get("followerCount").isNull()).isTrue();
            assertThat(view.get("followingCount").isNull()).isTrue();
            assertThat(view.get("nickname").isNull()).isTrue();
            assertThat(view.get("bio").isNull()).isTrue();
            assertThat(view.get("photo").isNull()).isTrue();
            assertThat(view.get("version").isNull()).isTrue();
        }

        /**
         * 관계 수는 내가 지금 볼 수 있는 상대만 센다(목록과 같은 열람 조건). 차단을 기록하면 팔로우가 정리되지만, 남은 행이 있어도
         * 차단이 막는지 본다. 후보가 나를 팔로우하면 나는 그 수에 들어간다.
         */
        @Test
        @DisplayName("공개 후보의 관계 수는 나와 차단, 비활성, 노출 제한인 상대를 빼고 센다. 후보가 팔로우하는 나는 센다")
        void countsOnlyVisibleRelations() throws Exception {
            UUID f = friend();
            UUID p = candidate(UUID.randomUUID(), "PUBLIC", f);
            UUID blockedFollower = activeProfile("PUBLIC");
            follow(blockedFollower, p);
            block(me, blockedFollower);
            UUID restrictedFollower = activeProfile("PUBLIC");
            follow(restrictedFollower, p);
            restrict(restrictedFollower, null);
            UUID withdrawingFollower = insertProfile(UUID.randomUUID(), insertAccount("WITHDRAWAL_PENDING"), true, "PUBLIC");
            follow(withdrawingFollower, p);
            follow(p, me);
            follow(p, activeProfile("PRIVATE"));
            UUID blockingFollowed = activeProfile("PUBLIC");
            follow(p, blockingFollowed);
            block(blockingFollowed, me);
            UUID deletedFollowed = activeProfile("PUBLIC");
            follow(p, deletedFollowed);
            delete(deletedFollowed);

            JsonNode view = json.readTree(get(bearer(me), "").body()).get("items").get(0).get("profile");

            assertThat(view.get("followerCount").asLong()).isEqualTo(1);
            assertThat(view.get("followingCount").asLong()).isEqualTo(2);
        }

        /** 본인은 자기 프로필과 제한 상태를 볼 수 있다(product-policy "삭제·차단·노출 제한"). */
        @Test
        @DisplayName("내 프로필이 노출 제한 중이어도 후보가 팔로우하는 나는 관계 수에 들어간다")
        void countsRestrictedViewerSelf() throws Exception {
            UUID f = friend();
            UUID p = candidate(UUID.randomUUID(), "PUBLIC", f);
            follow(p, me);
            restrict(me, null);

            JsonNode view = json.readTree(get(bearer(me), "").body()).get("items").get(0).get("profile");

            assertThat(view.get("followingCount").asLong()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("커서")
    class Cursor {

        @Test
        @DisplayName("형식이 잘못된 커서는 400 INVALID_CURSOR")
        void rejectsMalformed() throws Exception {
            String notJson = Base64.getUrlEncoder().withoutPadding().encodeToString("hello".getBytes(StandardCharsets.UTF_8));

            for (String cursor : List.of("!!!", notJson, "")) {
                assertError(get(bearer(me), "cursor=" + cursor), 400, "INVALID_CURSOR");
            }
        }

        @Test
        @DisplayName("다른 프로필에 발급된 커서는 같은 계정의 프로필이어도 400 INVALID_CURSOR")
        void rejectsCursorOfAnotherProfile() throws Exception {
            UUID f = friend();
            candidate(UUID.randomUUID(), "PUBLIC", f);
            candidate(UUID.randomUUID(), "PUBLIC", f);
            UUID sibling = insertProfile(UUID.randomUUID(), meAccount, false, "PUBLIC");
            String cursor = json.readTree(get(bearer(me), "limit=1").body()).get("nextCursor").asString();

            assertThat(get(bearer(me), "limit=1&cursor=" + cursor).statusCode()).isEqualTo(200);
            assertError(get(bearer(sibling), "limit=1&cursor=" + cursor), 400, "INVALID_CURSOR");
        }

        /**
         * PR #57 리뷰: 다른 목록의 커서는 키 모양도 달라 경로 검사가 없어도 400이 된다. 같은 프로필, 유효한 추천 정렬 키로 경로만 바꿔
         * 경로 검사만 확인한다(경로 검사를 지우면 이 테스트만 실패함을 2026-12-11 확인).
         */
        @Test
        @DisplayName("유효한 추천 정렬 키라도 다른 경로에 발급된 커서는 400 INVALID_CURSOR")
        void rejectsCursorOfAnotherRoute() throws Exception {
            String key = "{\"mutualCount\":1,\"id\":\"" + id(1) + "\"}";

            assertThat(get(bearer(me), "cursor=" + envelope(ROUTE, key)).statusCode()).isEqualTo(200);
            for (String route : List.of("GET /feed/home", "GET /me/notifications", "GET /discovery/places")) {
                assertError(get(bearer(me), "cursor=" + envelope(route, key)), 400, "INVALID_CURSOR");
            }
        }

        /** 서버는 1 이상의 정수만 발급한다. 그 밖의 모양은 모두 형식 오류다. */
        @Test
        @DisplayName("정렬 키의 겹지인 수가 1보다 작거나 정수가 아니거나 빠지면 400 INVALID_CURSOR, 1은 받는다")
        void mutualCountShape() throws Exception {
            for (String count : List.of("0", "-1", "1.5", "\"2\"", "true", "null", "2147483648")) {
                assertError(get(bearer(me), "cursor=" + keyCursor(count)), 400, "INVALID_CURSOR");
            }
            String missingCount = envelope(ROUTE, "{\"id\":\"" + id(1) + "\"}");
            String missingId = envelope(ROUTE, "{\"mutualCount\":1}");
            assertError(get(bearer(me), "cursor=" + missingCount), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "cursor=" + missingId), 400, "INVALID_CURSOR");

            assertThat(get(bearer(me), "cursor=" + keyCursor("1")).statusCode()).isEqualTo(200);
        }

        /** PR #57 리뷰: 키의 id가 null이면 SQL 행 비교가 NULL이 되어 빈 페이지가 200으로 나갈 수 있다. 누락과 명시적 null을 따로 본다. */
        @Test
        @DisplayName("정렬 키의 id가 null로 적혀 있거나 빠지면 400 INVALID_CURSOR")
        void rejectsNullOrMissingId() throws Exception {
            String nullId = envelope(ROUTE, "{\"mutualCount\":1,\"id\":null}");
            String missingId = envelope(ROUTE, "{\"mutualCount\":1}");

            assertError(get(bearer(me), "cursor=" + nullId), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "cursor=" + missingId), 400, "INVALID_CURSOR");
        }

        @Test
        @DisplayName("키로 이어 읽으면 같은 수의 더 작은 ID와 더 적은 수의 후보만 나온다")
        void continuesAfterKey() throws Exception {
            UUID f1 = friend();
            UUID f2 = friend();
            candidate(id(9), "PUBLIC", f1, f2);
            candidate(id(5), "PUBLIC", f1, f2);
            UUID smaller = candidate(id(3), "PUBLIC", f1, f2);
            UUID fewer = candidate(id(8), "PUBLIC", f1);

            String after = "{\"mutualCount\":2,\"id\":\"" + id(5) + "\"}";
            JsonNode items = json.readTree(get(bearer(me), "cursor=" + envelope(ROUTE, after)).body()).get("items");

            assertThat(ids(items)).containsExactly(smaller, fewer);
        }
    }

    @Test
    @DisplayName("두 번 불러도 같은 응답이다")
    void sameResultTwice() throws Exception {
        UUID f1 = friend();
        UUID f2 = friend();
        candidate(UUID.randomUUID(), "PUBLIC", f1, f2);
        candidate(UUID.randomUUID(), "PRIVATE", f2);

        JsonNode first = json.readTree(get(bearer(me), "").body());
        JsonNode second = json.readTree(get(bearer(me), "").body());

        assertThat(second).isEqualTo(first);
    }

    @Test
    @DisplayName("토큰이 없으면 limit과 cursor가 잘못돼도 401, 토큰의 프로필이 삭제됐으면 409. 오류에도 캐시 금지 헤더가 붙는다")
    void followsMemberRules() throws Exception {
        UUID deleted = insertProfile(UUID.randomUUID(), meAccount, false, "PUBLIC");
        delete(deleted);

        assertError(get(null, ""), 401, "AUTHENTICATION_REQUIRED");
        assertError(get(null, "limit=0&cursor=!!!"), 401, "AUTHENTICATION_REQUIRED");
        assertError(get(bearer(deleted), ""), 409, "PROFILE_UNAVAILABLE");
    }

    private List<UUID> recommended() throws Exception {
        return ids(json.readTree(get(bearer(me), "").body()).get("items"));
    }

    private static UUID id(int n) {
        return UUID.fromString("00000000-0000-7000-8000-%012d".formatted(n));
    }

    private static List<UUID> ids(JsonNode items) {
        List<UUID> ids = new ArrayList<>();
        items.forEach(item -> ids.add(UUID.fromString(item.get("profile").get("id").asString())));
        return ids;
    }

    private static List<String> reasons(JsonNode items) {
        List<String> reasons = new ArrayList<>();
        items.forEach(item -> reasons.add(item.get("reason").asString()));
        return reasons;
    }

    /** 내 프로필에 발급된 것처럼 만든 커서. */
    private String envelope(String route, String key) {
        String envelope = "{\"v\":1,\"r\":\"" + route + "\",\"c\":{},\"p\":\"" + me + "\",\"k\":" + key + "}";
        return Base64.getUrlEncoder().withoutPadding().encodeToString(envelope.getBytes(StandardCharsets.UTF_8));
    }

    /** @param countJson mutualCount 자리에 그대로 넣을 JSON 값 */
    private String keyCursor(String countJson) {
        return envelope(ROUTE, "{\"mutualCount\":" + countJson + ",\"id\":\"" + id(1) + "\"}");
    }

    private HttpResponse<String> get(String authorization, String query) throws Exception {
        String uri = "http://localhost:" + port + PATH + (query.isEmpty() ? "" : "?" + query);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(uri)).GET();
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String bearer(UUID profile) {
        UUID account = jdbc.queryForObject("SELECT account_id FROM profiles WHERE id = ?", UUID.class, profile);
        return "Bearer " + issuer.issue(account, UUID.randomUUID(), profile, 1, NOW, NOW.plus(Duration.ofDays(1))).value();
    }

    /** 실패해도 응답 본문이 찍히지 않게 고정 설명을 쓴다(PR #30 리뷰). */
    private void assertError(HttpResponse<String> res, int status, String code) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        assertThat(json.readTree(res.body()).get("code").asString()).as("오류 코드").isEqualTo(code);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
    }

    private UUID activeProfile(String visibility) {
        return insertProfile(UUID.randomUUID(), insertAccount("ACTIVE"), true, visibility);
    }

    /** 내가 팔로우하는 새 공개 프로필 */
    private UUID friend() {
        UUID profile = activeProfile("PUBLIC");
        follow(me, profile);
        return profile;
    }

    /** 새 프로필을 만들고 주어진 친구들이 팔로우하게 한다. */
    private UUID candidate(UUID id, String visibility, UUID... followedBy) {
        UUID profile = insertProfile(id, insertAccount("ACTIVE"), true, visibility);
        for (UUID follower : followedBy) {
            follow(follower, profile);
        }
        return profile;
    }

    private void follow(UUID follower, UUID followed) {
        jdbc.update("INSERT INTO follows (follower_profile_id, followed_profile_id, created_at) VALUES (?, ?, ?)", follower, followed, ts(NOW));
    }

    private void request(UUID requester, UUID target, String status) {
        boolean pending = status.equals("PENDING");
        jdbc.update("INSERT INTO follow_requests (id, requester_profile_id, target_profile_id, status, created_at, resolved_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", UUID.randomUUID(), requester, target, status, ts(NOW.minusSeconds(60)), pending ? null : ts(NOW));
    }

    private void block(UUID blocker, UUID blocked) {
        jdbc.update("INSERT INTO profile_blocks (blocker_profile_id, blocked_profile_id, created_at) VALUES (?, ?, ?)", blocker, blocked, ts(NOW));
    }

    private void delete(UUID profile) {
        jdbc.update("UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, nickname = NULL, visibility = NULL, "
                + "deleted_at = ? WHERE id = ?", ts(NOW), profile);
    }

    private UUID insertAccount(String status) {
        UUID id = UUID.randomUUID();
        boolean withdrawing = !status.equals("ACTIVE");
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, withdrawal_requested_at, purge_after, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                id, id + "@example.com", ts(NOW), status, withdrawing ? ts(NOW) : null,
                withdrawing ? ts(NOW.plus(Duration.ofDays(30))) : null, ts(NOW), ts(NOW));
        return id;
    }

    private UUID insertProfile(UUID id, UUID account, boolean isDefault, String visibility) {
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', ?, ?, ?, ?, ?)", id, account, isDefault, username(id), visibility, ts(NOW), ts(NOW));
        return id;
    }

    private static String username(UUID profile) {
        return "u" + profile.toString().substring(24);
    }

    private UUID insertMedia(UUID ownerProfile) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO media (id, owner_profile_id, storage_key, content_type, size_bytes, status, upload_expires_at, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'image/webp', 1024, 'READY', ?, ?, ?)", id, ownerProfile, "media/" + id, ts(NOW), ts(NOW), ts(NOW));
        return id;
    }

    /**
     * 프로필 노출 제한. 관리자 백엔드가 쓰는 테이블이라 스키마 소유 계정으로 넣는다.
     *
     * @param endedAt 끝난 제한이면 종료 시각, 진행 중이면 null
     */
    private void restrict(UUID profile, Instant endedAt) {
        if (admin == null) {
            admin = UUID.randomUUID();
            owner.update("INSERT INTO admin_accounts (id, email, password_hash, status, created_at, updated_at, activated_at) "
                    + "VALUES (?, ?, 'x', 'ACTIVE', ?, ?, ?)", admin, admin + "@admin.example.com", ts(NOW), ts(NOW), ts(NOW));
        }
        owner.update("INSERT INTO moderation_actions (id, target_type, target_id, subject_profile_id, action_type, reason_text, actor_admin_id, "
                        + "created_at, ended_at, retain_until) VALUES (?, 'PROFILE', ?, ?, 'RESTRICT_VISIBILITY', '테스트', ?, ?, ?, ?)",
                UUID.randomUUID(), profile, profile, admin, ts(NOW.minus(Duration.ofDays(2))),
                endedAt == null ? null : ts(endedAt), endedAt == null ? null : ts(endedAt.plus(Duration.ofDays(90))));
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        jdbc.update("DELETE FROM notifications");
        jdbc.update("DELETE FROM follow_requests");
        jdbc.update("DELETE FROM follows");
        jdbc.update("DELETE FROM profile_blocks");
        owner.update("DELETE FROM moderation_actions");
        owner.update("DELETE FROM admin_accounts");
        jdbc.update("UPDATE profiles SET photo_media_id = NULL");
        owner.update("DELETE FROM media");
        jdbc.update("DELETE FROM member_refresh_tokens");
        jdbc.update("DELETE FROM member_sessions");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM accounts");
        admin = null;
    }
}
