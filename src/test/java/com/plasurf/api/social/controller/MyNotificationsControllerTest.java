package com.plasurf.api.social.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 알림 목록 API를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/social.md "알림 목록 조회" 처리 조건(PR #12), design/api/README.md "페이지 조회",
 *       design/api/openapi/member/social.yaml listNotifications, NotificationPage, Notification, common.yaml InvalidPage
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, MyNotificationsControllerTest.TestBeans.class})
@DisplayName("알림 목록 API")
class MyNotificationsControllerTest {

    static final Instant NOW = Instant.parse("2026-12-11T03:00:00Z");
    private static final String NOTIFICATIONS = "/api/v1/me/notifications";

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
        meAccount = insertAccount("ACTIVE");
        me = insertProfile(meAccount, true);
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("알림이 없으면 items는 빈 배열, nextCursor는 null, unreadCount는 0이고 캐시 금지 헤더가 붙는다")
    void emptyPage() throws Exception {
        HttpResponse<String> res = get(bearer(me), "");

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        JsonNode body = json.readTree(res.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor", "unreadCount");
        assertThat(body.get("items").isArray()).isTrue();
        assertThat(body.get("items").size()).isZero();
        assertThat(body.get("nextCursor").isNull()).isTrue();
        assertThat(body.get("unreadCount").asLong()).isZero();
    }

    /** 무작위 UUID면 정렬 없이도 우연히 맞을 수 있어 같은 시각의 알림은 고정 UUID를 작은 것부터 넣는다. */
    @Test
    @DisplayName("생성 시각 내림차순, 같은 시각이면 id 내림차순이다. 남이 받은 알림은 없다")
    void ordersByCreatedAtThenId() throws Exception {
        UUID actor = visibleActor();
        UUID oldest = insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW.minus(Duration.ofDays(2)), null);
        UUID tieLow = insertNotification(id(1), me, actor, "FOLLOWER_ADDED", null, NOW.minus(Duration.ofDays(1)), null);
        UUID tieHigh = insertNotification(id(2), me, actor, "FOLLOWER_ADDED", null, NOW.minus(Duration.ofDays(1)), null);
        UUID newest = insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW, null);
        insertNotification(actor, me, "FOLLOWER_ADDED", null, NOW, null);

        JsonNode body = json.readTree(get(bearer(me), "").body());

        assertThat(ids(body.get("items"))).containsExactly(newest.toString(), tieHigh.toString(), tieLow.toString(), oldest.toString());
        assertThat(body.get("nextCursor").isNull()).isTrue();
    }

    @Test
    @DisplayName("limit 2로 끝까지 넘기면 같은 시각이 섞여 있어도 중복과 누락 없이 정렬 순서대로 모두 나오고, 마지막 nextCursor는 null이다")
    void pagesThroughWithoutGapsOrDuplicates() throws Exception {
        UUID actor = visibleActor();
        List<String> expected = List.of(
                insertNotification(id(9), me, actor, "FOLLOWER_ADDED", null, NOW, null),
                insertNotification(id(5), me, actor, "FOLLOWER_ADDED", null, NOW.minusSeconds(60), null),
                insertNotification(id(4), me, actor, "FOLLOWER_ADDED", null, NOW.minusSeconds(60), null),
                insertNotification(id(3), me, actor, "FOLLOWER_ADDED", null, NOW.minusSeconds(60), null),
                insertNotification(id(7), me, actor, "FOLLOWER_ADDED", null, NOW.minusSeconds(120), null)).stream()
                .map(UUID::toString).toList();

        List<String> seen = new ArrayList<>();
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
    @DisplayName("limit은 기본 20이고 1과 100은 받는다. 정확히 limit건이면 nextCursor는 null이다")
    void limitBoundaries() throws Exception {
        UUID actor = visibleActor();
        for (int i = 0; i < 21; i++) {
            insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW.minusSeconds(i), null);
        }

        JsonNode byDefault = json.readTree(get(bearer(me), "").body());
        JsonNode one = json.readTree(get(bearer(me), "limit=1").body());
        JsonNode max = json.readTree(get(bearer(me), "limit=100").body());
        JsonNode exact = json.readTree(get(bearer(me), "limit=21").body());

        assertThat(byDefault.get("items").size()).isEqualTo(20);
        assertThat(byDefault.get("nextCursor").isNull()).isFalse();
        assertThat(one.get("items").size()).isEqualTo(1);
        assertThat(one.get("nextCursor").isNull()).isFalse();
        assertThat(max.get("items").size()).isEqualTo(21);
        assertThat(max.get("nextCursor").isNull()).isTrue();
        assertThat(exact.get("items").size()).isEqualTo(21);
        assertThat(exact.get("nextCursor").isNull()).as("정확히 limit건이면 다음 페이지가 없다").isTrue();
    }

    @Test
    @DisplayName("limit이 0, 101, 정수가 아니거나 비어 있으면 400 VALIDATION_FAILED")
    void rejectsInvalidLimit() throws Exception {
        for (String query : List.of("limit=0", "limit=101", "limit=abc", "limit=1.5", "limit=", "limit=-1", "limit=1&limit=2")) {
            assertError(get(bearer(me), query), 400, "VALIDATION_FAILED");
        }
    }

    @Test
    @DisplayName("형식이 잘못된 커서는 400 INVALID_CURSOR")
    void rejectsMalformedCursor() throws Exception {
        String notJson = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("hello".getBytes());
        String wrongShape = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"v\":1,\"r\":\"GET /me/notifications\",\"c\":{},\"p\":\"" + me + "\",\"k\":{\"id\":\"" + me + "\"}}").getBytes());

        for (String cursor : List.of("!!!", notJson, wrongShape, "")) {
            assertError(get(bearer(me), "cursor=" + cursor), 400, "INVALID_CURSOR");
        }
    }

    /**
     * PR #51 리뷰: Instant로는 읽히지만 UTC OffsetDateTime으로 바꿀 수 없거나(Instant.MAX) PostgreSQL timestamptz 범위를 벗어나는
     * 정렬 키가 500이 됐다. 형식이 잘못된 커서라 400 INVALID_CURSOR여야 한다.
     */
    @Test
    @DisplayName("정렬 키의 시각이 저장할 수 없는 범위면 400 INVALID_CURSOR다. 500이 아니다")
    void rejectsSortKeyOutOfRange() throws Exception {
        for (String createdAt : List.of("+1000000000-12-31T23:59:59.999999999Z", "+300000-01-01T00:00:00Z",
                "-5000-01-01T00:00:00Z", "+10000-01-01T00:00:00Z", "0000-12-31T23:59:59.999999Z")) {
            assertError(get(bearer(me), "cursor=" + forgedCursor(createdAt)), 400, "INVALID_CURSOR");
        }
    }

    @Test
    @DisplayName("정렬 키의 시각이 허용 범위의 양 끝(0001년 처음, 9999년 끝)이면 받는다")
    void acceptsSortKeyAtRangeEdges() throws Exception {
        UUID actor = visibleActor();
        UUID notification = insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW, null);

        HttpResponse<String> latest = get(bearer(me), "cursor=" + forgedCursor("9999-12-31T23:59:59.999999Z"));
        HttpResponse<String> earliest = get(bearer(me), "cursor=" + forgedCursor("0001-01-01T00:00:00Z"));

        assertThat(latest.statusCode()).isEqualTo(200);
        assertThat(ids(json.readTree(latest.body()).get("items"))).containsExactly(notification.toString());
        assertThat(earliest.statusCode()).isEqualTo(200);
        assertThat(json.readTree(earliest.body()).get("items").size()).isZero();
    }

    /** 내 프로필에 발급된 것처럼 만든 커서. 정렬 키의 시각만 바꾼다. */
    private String forgedCursor(String createdAt) {
        String envelope = "{\"v\":1,\"r\":\"GET /me/notifications\",\"c\":{},\"p\":\"" + me + "\",\"k\":{\"createdAt\":\"" + createdAt
                + "\",\"id\":\"" + id(1) + "\"}}";
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(envelope.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("다른 프로필에 발급된 커서는 같은 계정의 프로필이어도 400 INVALID_CURSOR")
    void rejectsCursorOfAnotherProfile() throws Exception {
        UUID actor = visibleActor();
        insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW, null);
        insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW.minusSeconds(1), null);
        UUID sibling = insertProfile(meAccount, false);
        String cursor = json.readTree(get(bearer(me), "limit=1").body()).get("nextCursor").asString();

        HttpResponse<String> mine = get(bearer(me), "limit=1&cursor=" + cursor);
        HttpResponse<String> other = get(bearer(sibling), "limit=1&cursor=" + cursor);

        assertThat(mine.statusCode()).isEqualTo(200);
        assertError(other, 400, "INVALID_CURSOR");
    }

    @Test
    @DisplayName("kind는 followRequestReceived, followRequestApproved, followerAdded로 바뀌고 항목 필드는 문서의 여섯 개다")
    void convertsKind() throws Exception {
        UUID actor = visibleActor();
        insertNotification(me, actor, "FOLLOW_REQUEST_RECEIVED", null, NOW, null);
        insertNotification(me, actor, "FOLLOW_REQUEST_APPROVED", null, NOW.minusSeconds(1), null);
        insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW.minusSeconds(2), null);

        JsonNode items = json.readTree(get(bearer(me), "").body()).get("items");

        assertThat(items.get(0).get("kind").asString()).isEqualTo("followRequestReceived");
        assertThat(items.get(1).get("kind").asString()).isEqualTo("followRequestApproved");
        assertThat(items.get(2).get("kind").asString()).isEqualTo("followerAdded");
        assertThat(items.get(0).propertyNames())
                .containsExactlyInAnyOrder("id", "kind", "createdAt", "readAt", "actor", "followRequestId");
        assertThat(Instant.parse(items.get(0).get("createdAt").asString())).isEqualTo(NOW);
    }

    @Test
    @DisplayName("볼 수 있는 행위자는 ProfileRef { id, username, nickname, photo }이고 사진은 MediaRef다")
    void visibleActorIsProfileRef() throws Exception {
        UUID actor = visibleActor();
        UUID media = insertMedia(actor);
        jdbc.update("UPDATE profiles SET nickname = '행위자', photo_media_id = ? WHERE id = ?", media, actor);
        insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW, null);

        JsonNode ref = json.readTree(get(bearer(me), "").body()).get("items").get(0).get("actor");

        assertThat(ref.propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo");
        assertThat(ref.get("id").asString()).isEqualTo(actor.toString());
        assertThat(ref.get("username").asString()).isEqualTo(username(actor));
        assertThat(ref.get("nickname").asString()).isEqualTo("행위자");
        assertThat(ref.get("photo").get("id").asString()).isEqualTo(media.toString());
        assertThat(ref.get("photo").get("accessPath").asString()).isEqualTo("/profiles/" + actor + "/photo/" + media);
    }

    @Test
    @DisplayName("행위자 프로필 삭제, 계정 탈퇴 예약, 진행 중인 노출 제한, 어느 방향의 차단이면 actor는 null이고 알림은 남는다. 끝난 제한은 막지 않는다")
    void hidesActorWhoCannotBeSeen() throws Exception {
        UUID deleted = insertProfile(insertAccount("ACTIVE"), false);
        UUID withdrawing = insertProfile(insertAccount("WITHDRAWAL_PENDING"), true);
        UUID restricted = visibleActor();
        restrict(restricted, null);
        UUID iBlocked = visibleActor();
        block(me, iBlocked);
        UUID blockedMe = visibleActor();
        block(blockedMe, me);
        UUID released = visibleActor();
        restrict(released, NOW.minus(Duration.ofDays(1)));
        UUID nDeleted = insertNotification(me, deleted, "FOLLOWER_ADDED", null, NOW, null);
        jdbc.update("UPDATE profiles SET status = 'DELETED', username = NULL, nickname = NULL, visibility = NULL, deleted_at = ? WHERE id = ?",
                ts(NOW), deleted);
        UUID nWithdrawing = insertNotification(me, withdrawing, "FOLLOWER_ADDED", null, NOW.minusSeconds(1), null);
        UUID nRestricted = insertNotification(me, restricted, "FOLLOWER_ADDED", null, NOW.minusSeconds(2), null);
        UUID nIBlocked = insertNotification(me, iBlocked, "FOLLOWER_ADDED", null, NOW.minusSeconds(3), null);
        UUID nBlockedMe = insertNotification(me, blockedMe, "FOLLOWER_ADDED", null, NOW.minusSeconds(4), null);
        UUID nReleased = insertNotification(me, released, "FOLLOWER_ADDED", null, NOW.minusSeconds(5), null);

        JsonNode items = json.readTree(get(bearer(me), "").body()).get("items");

        assertThat(ids(items)).containsExactly(nDeleted.toString(), nWithdrawing.toString(), nRestricted.toString(),
                nIBlocked.toString(), nBlockedMe.toString(), nReleased.toString());
        for (int i = 0; i < 5; i++) {
            assertThat(items.get(i).get("actor").isNull()).as("볼 수 없는 행위자 %d", i).isTrue();
        }
        assertThat(items.get(5).get("actor").get("id").asString()).as("끝난 제한").isEqualTo(released.toString());
    }

    @Nested
    @DisplayName("followRequestId")
    class FollowRequestId {

        @Test
        @DisplayName("받은 요청 알림이고 요청이 대기 중이며 내가 대상이고 행위자를 볼 수 있으면 요청 ID다")
        void pendingRequestToMe() throws Exception {
            UUID actor = visibleActor();
            UUID request = insertRequest(actor, me, "PENDING");
            insertNotification(me, actor, "FOLLOW_REQUEST_RECEIVED", request, NOW, null);

            JsonNode item = json.readTree(get(bearer(me), "").body()).get("items").get(0);

            assertThat(item.get("followRequestId").asString()).isEqualTo(request.toString());
        }

        @Test
        @DisplayName("요청이 처리됐거나, 행위자를 볼 수 없거나, 내가 대상이 아니거나, 받은 요청 알림이 아니면 null이다")
        void nullOtherwise() throws Exception {
            UUID approvedBy = visibleActor();
            UUID approved = insertRequest(approvedBy, me, "APPROVED");
            UUID blockedActor = visibleActor();
            UUID blockedRequest = insertRequest(blockedActor, me, "PENDING");
            block(me, blockedActor);
            UUID stranger = visibleActor();
            UUID notMine = insertRequest(visibleActor(), stranger, "PENDING");
            UUID approvedKindActor = visibleActor();
            UUID pendingForApprovedKind = insertRequest(approvedKindActor, me, "PENDING");
            insertNotification(me, approvedBy, "FOLLOW_REQUEST_RECEIVED", approved, NOW, null);
            insertNotification(me, blockedActor, "FOLLOW_REQUEST_RECEIVED", blockedRequest, NOW.minusSeconds(1), null);
            insertNotification(me, stranger, "FOLLOW_REQUEST_RECEIVED", notMine, NOW.minusSeconds(2), null);
            insertNotification(me, approvedKindActor, "FOLLOW_REQUEST_APPROVED", pendingForApprovedKind, NOW.minusSeconds(3), null);

            JsonNode items = json.readTree(get(bearer(me), "").body()).get("items");

            assertThat(items.size()).isEqualTo(4);
            items.forEach(item -> assertThat(item.get("followRequestId").isNull()).isTrue());
            assertThat(items.get(0).get("actor").isNull()).as("처리된 요청이어도 행위자는 보인다").isFalse();
        }
    }

    @Test
    @DisplayName("unreadCount는 현재 페이지, 볼 수 없는 행위자와 관계없이 내 읽지 않은 알림 전체 수다")
    void countsAllUnread() throws Exception {
        UUID actor = visibleActor();
        UUID hidden = visibleActor();
        block(hidden, me);
        insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW, null);
        insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW.minusSeconds(1), NOW);
        insertNotification(me, hidden, "FOLLOWER_ADDED", null, NOW.minusSeconds(2), null);
        insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW.minusSeconds(3), null);
        insertNotification(actor, me, "FOLLOWER_ADDED", null, NOW, null);

        JsonNode body = json.readTree(get(bearer(me), "limit=1").body());

        assertThat(body.get("items").size()).isEqualTo(1);
        assertThat(body.get("unreadCount").asLong()).isEqualTo(3);
    }

    @Test
    @DisplayName("목록 조회는 읽음 시각을 바꾸지 않는다. 읽은 알림의 readAt은 그 시각, 안 읽은 알림은 null이다")
    void keepsReadAt() throws Exception {
        UUID actor = visibleActor();
        Instant readAt = NOW.minus(Duration.ofHours(1));
        UUID unread = insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW, null);
        UUID read = insertNotification(me, actor, "FOLLOWER_ADDED", null, NOW.minus(Duration.ofHours(2)), readAt);

        JsonNode first = json.readTree(get(bearer(me), "").body());
        JsonNode second = json.readTree(get(bearer(me), "").body());

        assertThat(first.get("items").get(0).get("readAt").isNull()).isTrue();
        assertThat(Instant.parse(first.get("items").get(1).get("readAt").asString())).isEqualTo(readAt);
        assertThat(second).as("두 번 불러도 같다").isEqualTo(first);
        assertThat(readAtInDb(unread)).isNull();
        assertThat(readAtInDb(read)).isEqualTo(readAt);
    }

    @Test
    @DisplayName("토큰이 없으면 limit이 잘못돼도 401, 토큰의 프로필이 삭제됐으면 409")
    void followsMemberRules() throws Exception {
        UUID deleted = insertProfile(meAccount, false);
        jdbc.update("UPDATE profiles SET status = 'DELETED', username = NULL, nickname = NULL, visibility = NULL, deleted_at = ? WHERE id = ?",
                ts(NOW), deleted);

        assertError(get(null, ""), 401, "AUTHENTICATION_REQUIRED");
        assertError(get(null, "limit=0&cursor=!!!"), 401, "AUTHENTICATION_REQUIRED");
        assertError(get(bearer(deleted), ""), 409, "PROFILE_UNAVAILABLE");
    }

    private static UUID id(int n) {
        return UUID.fromString("00000000-0000-7000-8000-%012d".formatted(n));
    }

    private static List<String> ids(JsonNode items) {
        List<String> ids = new ArrayList<>();
        items.forEach(item -> ids.add(item.get("id").asString()));
        return ids;
    }

    private HttpResponse<String> get(String authorization, String query) throws Exception {
        String uri = "http://localhost:" + port + NOTIFICATIONS + (query.isEmpty() ? "" : "?" + query);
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

    private UUID visibleActor() {
        return insertProfile(insertAccount("ACTIVE"), true);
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

    private UUID insertProfile(UUID account, boolean isDefault) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', ?, ?, 'PUBLIC', ?, ?)", id, account, isDefault, username(id), ts(NOW), ts(NOW));
        return id;
    }

    private static String username(UUID profile) {
        return "u" + profile.toString().substring(24);
    }

    private UUID insertNotification(UUID recipient, UUID actor, String kind, UUID request, Instant createdAt, Instant readAt) {
        return insertNotification(UUID.randomUUID(), recipient, actor, kind, request, createdAt, readAt);
    }

    private UUID insertNotification(UUID id, UUID recipient, UUID actor, String kind, UUID request, Instant createdAt, Instant readAt) {
        jdbc.update("INSERT INTO notifications (id, recipient_profile_id, actor_profile_id, kind, follow_request_id, created_at, read_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)", id, recipient, actor, kind, request, ts(createdAt), readAt == null ? null : ts(readAt));
        return id;
    }

    private UUID insertRequest(UUID requester, UUID target, String status) {
        UUID id = UUID.randomUUID();
        boolean pending = status.equals("PENDING");
        jdbc.update("INSERT INTO follow_requests (id, requester_profile_id, target_profile_id, status, created_at, resolved_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", id, requester, target, status, ts(NOW), pending ? null : ts(NOW));
        return id;
    }

    private void block(UUID blocker, UUID blocked) {
        jdbc.update("INSERT INTO profile_blocks (blocker_profile_id, blocked_profile_id, created_at) VALUES (?, ?, ?)", blocker, blocked, ts(NOW));
    }

    /**
     * 노출 제한은 관리자 백엔드가 쓰는 테이블이라 회원 계정은 읽기만 한다. 스키마 소유 계정으로 넣는다.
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

    private UUID insertMedia(UUID ownerProfile) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO media (id, owner_profile_id, storage_key, content_type, size_bytes, status, upload_expires_at, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'image/webp', 1024, 'READY', ?, ?, ?)", id, ownerProfile, "profiles/" + id, ts(NOW), ts(NOW), ts(NOW));
        return id;
    }

    private Instant readAtInDb(UUID notification) {
        Timestamp value = jdbc.queryForObject("SELECT read_at FROM notifications WHERE id = ?", Timestamp.class, notification);
        return value == null ? null : value.toInstant();
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        jdbc.update("DELETE FROM notifications");
        jdbc.update("DELETE FROM follow_requests");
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
