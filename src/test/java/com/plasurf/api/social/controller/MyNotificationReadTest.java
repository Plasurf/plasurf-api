package com.plasurf.api.social.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 알림 읽음 처리를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/social.md "알림 읽음 처리", "알림 목록 조회" 처리 조건(actor, followRequestId), "알림 형식과 신고 처리",
 *       design/api/openapi/member/social.yaml markNotificationRead, Notification
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("알림 읽음 처리 API")
class MyNotificationReadTest {

    static final Instant NOW = FixedTestClock.NOW;

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private SocialFixture f;
    private UUID me;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        f.clear();
        me = f.privateMember();
    }

    @AfterEach
    void tearDown() {
        f.clear();
    }

    private HttpResponse<String> read(UUID profile, UUID notification) throws Exception {
        return f.send("PUT", "/me/notifications/" + notification + "/read", f.bearer(profile), null);
    }

    private Instant readAt(UUID notification) {
        Timestamp value = jdbc.queryForObject("SELECT read_at FROM notifications WHERE id = ?", Timestamp.class, notification);
        return value == null ? null : value.toInstant();
    }

    @Test
    @DisplayName("읽지 않은 알림을 열면 지금 시각을 read_at에 기록하고 Notification 모양으로 돌려준다. 캐시 금지 헤더가 붙는다")
    void marksRead() throws Exception {
        UUID actor = f.member();
        UUID notification = f.notification(me, actor, "FOLLOWER_ADDED", null, null);

        HttpResponse<String> res = read(me, notification);

        assertThat(res.statusCode()).isEqualTo(200);
        f.assertNoStore(res);
        JsonNode body = f.body(res);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("id", "kind", "createdAt", "readAt", "actor", "followRequestId");
        assertThat(body.get("id").asString()).isEqualTo(notification.toString());
        assertThat(body.get("kind").asString()).isEqualTo("followerAdded");
        assertThat(Instant.parse(body.get("readAt").asString())).isEqualTo(NOW);
        assertThat(body.get("actor").get("id").asString()).isEqualTo(actor.toString());
        assertThat(body.get("followRequestId").isNull()).isTrue();
        assertThat(readAt(notification)).isEqualTo(NOW);
    }

    @Test
    @DisplayName("이미 읽은 알림은 최초 읽음 시각을 유지한다. 두 번 열어도 같다")
    void keepsFirstReadAt() throws Exception {
        Instant first = NOW.minus(Duration.ofHours(3));
        UUID notification = f.notification(me, f.member(), "FOLLOWER_ADDED", null, first);

        JsonNode once = f.body(read(me, notification));
        JsonNode twice = f.body(read(me, notification));

        assertThat(Instant.parse(once.get("readAt").asString())).isEqualTo(first);
        assertThat(twice).isEqualTo(once);
        assertThat(readAt(notification)).isEqualTo(first);
    }

    @Test
    @DisplayName("다른 알림의 읽음 상태는 바꾸지 않는다")
    void onlyThatNotification() throws Exception {
        UUID actor = f.member();
        UUID target = f.notification(me, actor, "FOLLOWER_ADDED", null, null);
        UUID other = f.notification(me, actor, "FOLLOWER_ADDED", null, null);

        read(me, target);

        assertThat(readAt(other)).isNull();
        assertThat(f.body(f.send("GET", "/me/notifications", f.bearer(me), null)).get("unreadCount").asLong()).isEqualTo(1);
    }

    @Test
    @DisplayName("대기 중인 받은 요청 알림은 followRequestId가 있고, 행위자를 볼 수 없으면 actor와 followRequestId가 null이다(목록과 같은 조건)")
    void sameConditionsAsList() throws Exception {
        UUID requester = f.member();
        UUID request = f.request(requester, me, "PENDING");
        UUID pending = f.notification(me, requester, "FOLLOW_REQUEST_RECEIVED", request, null);
        UUID hiddenRequester = f.member();
        UUID hiddenRequest = f.request(hiddenRequester, me, "PENDING");
        UUID hidden = f.notification(me, hiddenRequester, "FOLLOW_REQUEST_RECEIVED", hiddenRequest, null);
        f.restrict(hiddenRequester, null);
        UUID resolvedRequester = f.member();
        UUID resolved = f.notification(me, resolvedRequester, "FOLLOW_REQUEST_RECEIVED",
                f.request(resolvedRequester, me, "APPROVED"), null);

        JsonNode pendingBody = f.body(read(me, pending));
        JsonNode hiddenBody = f.body(read(me, hidden));
        JsonNode resolvedBody = f.body(read(me, resolved));

        assertThat(pendingBody.get("kind").asString()).isEqualTo("followRequestReceived");
        assertThat(pendingBody.get("followRequestId").asString()).isEqualTo(request.toString());
        assertThat(hiddenBody.get("actor").isNull()).isTrue();
        assertThat(hiddenBody.get("followRequestId").isNull()).isTrue();
        assertThat(readAt(hidden)).as("행위자를 볼 수 없어도 읽음은 기록한다").isEqualTo(NOW);
        assertThat(resolvedBody.get("actor").get("id").asString()).isEqualTo(resolvedRequester.toString());
        assertThat(resolvedBody.get("followRequestId").isNull()).isTrue();
    }

    @Test
    @DisplayName("남이 받은 알림은 404이고 읽음을 기록하지 않는다. 없는 알림도 404다")
    void othersNotification() throws Exception {
        UUID other = f.member();
        UUID theirs = f.notification(other, me, "FOLLOWER_ADDED", null, null);
        UUID sibling = f.profile(jdbc.queryForObject("SELECT account_id FROM profiles WHERE id = ?", UUID.class, me), "PUBLIC");
        UUID siblings = f.notification(sibling, other, "FOLLOWER_ADDED", null, null);

        f.assertError(read(me, theirs), 404, "NOT_FOUND");
        f.assertError(read(me, siblings), 404, "NOT_FOUND");
        f.assertError(read(me, UUID.randomUUID()), 404, "NOT_FOUND");

        assertThat(readAt(theirs)).isNull();
        assertThat(readAt(siblings)).isNull();
    }

    @Test
    @DisplayName("토큰이 없으면 401(경로 ID가 잘못돼도), 경로 ID가 UUID가 아니면 400 VALIDATION_FAILED다")
    void memberRules() throws Exception {
        UUID notification = f.notification(me, f.member(), "FOLLOWER_ADDED", null, null);

        f.assertError(f.send("PUT", "/me/notifications/" + notification + "/read", null, null), 401, "AUTHENTICATION_REQUIRED");
        f.assertError(f.send("PUT", "/me/notifications/xyz/read", null, null), 401, "AUTHENTICATION_REQUIRED");
        f.assertError(f.send("PUT", "/me/notifications/xyz/read", f.bearer(me), null), 400, "VALIDATION_FAILED");
        assertThat(readAt(notification)).isNull();
    }
}
