package com.plasurf.api.social.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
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
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 친한 친구 목록, 지정, 해제를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/social.md "친한 친구 목록 조회", "친한 친구 지정", "친한 친구 해제", "대상 확인과 반복 요청", "목록"
 *       (plasurf-docs PR #18, #21 = 8f0c64e), design/api/openapi/member/social.yaml listCloseFriends, setCloseFriend, removeCloseFriend,
 *       components.yaml ProfilePage, policies/product-policy.md "공개 설정 변경과 친한 친구"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("친한 친구 목록, 지정, 해제 API")
class CloseFriendsControllerTest {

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
        me = f.member();
    }

    @AfterEach
    void tearDown() {
        f.clear();
    }

    private HttpResponse<String> designate(UUID target) throws Exception {
        return f.send("PUT", "/me/close-friends/" + target, f.bearer(me), null);
    }

    private HttpResponse<String> remove(UUID target) throws Exception {
        return f.send("DELETE", "/me/close-friends/" + target, f.bearer(me), null);
    }

    private HttpResponse<String> list(UUID viewer, String query) throws Exception {
        return f.send("GET", "/me/close-friends" + (query.isEmpty() ? "" : "?" + query), f.bearer(viewer), null);
    }

    private Instant closeFriendAt(UUID follower, UUID followed) {
        Timestamp value = (Timestamp) f.followRow(follower, followed).get("close_friend_at");
        return value == null ? null : value.toInstant();
    }

    private static UUID id(int n) {
        return UUID.fromString("00000000-0000-7000-8000-%012d".formatted(n));
    }

    private UUID memberWithId(UUID id) {
        UUID account = f.account("ACTIVE");
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', true, ?, 'PUBLIC', ?, ?)", id, account, SocialFixture.username(id), SocialFixture.ts(NOW), SocialFixture.ts(NOW));
        return id;
    }

    private static List<String> ids(JsonNode items) {
        List<String> ids = new ArrayList<>();
        items.forEach(item -> ids.add(item.get("id").asString()));
        return ids;
    }

    @Nested
    @DisplayName("지정")
    class Designate {

        @Test
        @DisplayName("팔로우 중인 상대를 지정하면 204이고 지정 시각이 지금이다. 관계 상태의 closeFriend가 true가 되고 알림은 없다")
        void designatesFollowed() throws Exception {
            UUID target = f.privateMember();
            f.follow(me, target, false);

            HttpResponse<String> res = designate(target);

            assertThat(res.statusCode()).isEqualTo(204);
            f.assertNoStore(res);
            assertThat(res.body()).isEmpty();
            assertThat(closeFriendAt(me, target)).isEqualTo(NOW);
            assertThat(f.body(f.send("GET", "/profiles/" + target + "/relationship", f.bearer(me), null)).get("closeFriend").asBoolean()).isTrue();
            assertThat(f.allNotifications()).isZero();
        }

        @Test
        @DisplayName("이미 지정했으면 204이고 처음 지정 시각을 유지한다")
        void repeatKeepsTime() throws Exception {
            UUID target = f.member();
            Instant first = NOW.minusSeconds(3600);
            f.follow(me, target, first);

            assertThat(designate(target).statusCode()).isEqualTo(204);

            assertThat(closeFriendAt(me, target)).isEqualTo(first);
        }

        @Test
        @DisplayName("팔로우하지 않거나 대기 요청만 있거나 상대만 나를 팔로우하면 403이고 아무것도 만들지 않는다")
        void notFollowing() throws Exception {
            UUID stranger = f.member();
            UUID requested = f.privateMember();
            f.request(me, requested, "PENDING");
            UUID followsMe = f.member();
            f.follow(followsMe, me, false);

            f.assertError(designate(stranger), 403, "FORBIDDEN");
            f.assertError(designate(requested), 403, "FORBIDDEN");
            f.assertError(designate(followsMe), 403, "FORBIDDEN");

            assertThat(f.following(me, stranger)).isFalse();
            assertThat(closeFriendAt(followsMe, me)).isNull();
        }

        @Test
        @DisplayName("어느 방향이든 차단 관계면 팔로우 행이 남아 있어도 403이다")
        void blocked() throws Exception {
            UUID iBlocked = f.member();
            f.follow(me, iBlocked, false);
            f.block(me, iBlocked);
            UUID blockedMe = f.member();
            f.follow(me, blockedMe, false);
            f.block(blockedMe, me);

            f.assertError(designate(iBlocked), 403, "FORBIDDEN");
            f.assertError(designate(blockedMe), 403, "FORBIDDEN");

            assertThat(closeFriendAt(me, iBlocked)).isNull();
            assertThat(closeFriendAt(me, blockedMe)).isNull();
        }

        @Test
        @DisplayName("자기 자신이면 403, 대상이 없거나 삭제, 계정 비활성, 노출 제한이면 404다")
        void selfAndHidden() throws Exception {
            UUID deleted = f.member();
            f.follow(me, deleted, false);
            f.deleteProfile(deleted);
            UUID withdrawing = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
            f.follow(me, withdrawing, false);
            UUID restricted = f.member();
            f.follow(me, restricted, false);
            f.restrict(restricted, null);

            f.assertError(designate(me), 403, "FORBIDDEN");
            for (UUID hidden : List.of(UUID.randomUUID(), deleted, withdrawing, restricted)) {
                f.assertError(designate(hidden), 404, "NOT_FOUND");
            }
            assertThat(closeFriendAt(me, restricted)).isNull();
        }

        @Test
        @DisplayName("토큰이 없으면 경로 ID가 잘못돼도 401, 토큰이 있고 경로 ID가 UUID가 아니면 400이다")
        void memberRules() throws Exception {
            f.assertError(f.send("PUT", "/me/close-friends/xyz", null, null), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(f.send("PUT", "/me/close-friends/xyz", f.bearer(me), null), 400, "VALIDATION_FAILED");
        }
    }

    @Nested
    @DisplayName("해제")
    class Remove {

        @Test
        @DisplayName("지정만 지우고 팔로우는 유지한다. 204이고 알림은 없다")
        void keepsFollow() throws Exception {
            UUID target = f.member();
            f.follow(me, target, true);
            f.follow(target, me, true);

            HttpResponse<String> res = remove(target);

            assertThat(res.statusCode()).isEqualTo(204);
            f.assertNoStore(res);
            assertThat(f.following(me, target)).isTrue();
            assertThat(closeFriendAt(me, target)).isNull();
            assertThat(closeFriendAt(target, me)).as("반대 방향 지정은 그대로").isEqualTo(NOW);
            assertThat(f.allNotifications()).isZero();
        }

        @Test
        @DisplayName("지정이나 팔로우가 없어도, 차단 관계여도 204다")
        void nothingToRemove() throws Exception {
            UUID stranger = f.member();
            UUID blockedMe = f.member();
            f.block(blockedMe, me);

            assertThat(remove(stranger).statusCode()).isEqualTo(204);
            assertThat(remove(blockedMe).statusCode()).isEqualTo(204);
        }

        @Test
        @DisplayName("자기 자신이면 403, 대상이 없거나 숨김이면 404다")
        void selfAndHidden() throws Exception {
            UUID restricted = f.member();
            f.follow(me, restricted, true);
            f.restrict(restricted, null);

            f.assertError(remove(me), 403, "FORBIDDEN");
            f.assertError(remove(restricted), 404, "NOT_FOUND");
            f.assertError(remove(UUID.randomUUID()), 404, "NOT_FOUND");
            assertThat(closeFriendAt(me, restricted)).isEqualTo(NOW);
        }

        @Test
        @DisplayName("토큰이 없으면 401이다")
        void requiresMember() throws Exception {
            f.assertError(f.send("DELETE", "/me/close-friends/" + f.member(), null, null), 401, "AUTHENTICATION_REQUIRED");
        }
    }

    @Nested
    @DisplayName("목록")
    class ListCloseFriends {

        @Test
        @DisplayName("내가 지정한 친한 친구만 ProfileRef로 보여 주고 캐시 금지 헤더가 붙는다. 지정하지 않은 팔로우와 남의 지정은 없다")
        void onlyMine() throws Exception {
            UUID close = f.member();
            UUID media = f.media(close);
            f.follow(me, close, true);
            f.follow(me, f.member(), false);
            UUID designatedMe = f.member();
            f.follow(designatedMe, me, true);

            HttpResponse<String> res = list(me, "");

            assertThat(res.statusCode()).isEqualTo(200);
            f.assertNoStore(res);
            JsonNode body = f.body(res);
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
            assertThat(ids(body.get("items"))).containsExactly(close.toString());
            JsonNode item = body.get("items").get(0);
            assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo");
            assertThat(item.get("username").asString()).isEqualTo(SocialFixture.username(close));
            assertThat(item.get("photo").get("id").asString()).isEqualTo(media.toString());
            assertThat(body.get("nextCursor").isNull()).isTrue();
        }

        @Test
        @DisplayName("지금 볼 수 없는 상대(삭제, 계정 비활성, 노출 제한, 어느 방향이든 차단)는 빠진다. 끝난 노출 제한은 보인다")
        void hidesUnseen() throws Exception {
            UUID deleted = f.member();
            f.follow(me, deleted, true);
            f.deleteProfile(deleted);
            UUID withdrawing = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
            f.follow(me, withdrawing, true);
            UUID restricted = f.member();
            f.follow(me, restricted, true);
            f.restrict(restricted, null);
            UUID blockedMe = f.member();
            f.follow(me, blockedMe, true);
            f.block(blockedMe, me);
            UUID released = f.member();
            f.follow(me, released, true);
            f.restrict(released, NOW.minusSeconds(60));

            assertThat(ids(f.body(list(me, "")).get("items"))).containsExactly(released.toString());
        }

        @Test
        @DisplayName("지정 시각 내림차순, 같으면 프로필 ID 내림차순이고 limit 2로 끝까지 넘기면 중복과 누락이 없다")
        void ordersAndPages() throws Exception {
            List<UUID> expected = List.of(memberWithId(id(9)), memberWithId(id(5)), memberWithId(id(4)), memberWithId(id(3)), memberWithId(id(7)));
            f.follow(me, id(9), NOW);
            f.follow(me, id(4), NOW.minusSeconds(60));
            f.follow(me, id(3), NOW.minusSeconds(60));
            f.follow(me, id(5), NOW.minusSeconds(60));
            f.follow(me, id(7), NOW.minusSeconds(120));

            List<String> seen = new ArrayList<>();
            List<Integer> sizes = new ArrayList<>();
            String cursor = null;
            do {
                JsonNode body = f.body(list(me, "limit=2" + (cursor == null ? "" : "&cursor=" + cursor)));
                sizes.add(body.get("items").size());
                seen.addAll(ids(body.get("items")));
                cursor = body.get("nextCursor").isNull() ? null : body.get("nextCursor").asString();
            } while (cursor != null && sizes.size() < 10);

            assertThat(sizes).containsExactly(2, 2, 1);
            assertThat(seen).containsExactlyElementsOf(expected.stream().map(UUID::toString).toList());
        }

        @Test
        @DisplayName("limit 범위 밖, 같은 쿼리 여러 번은 400 VALIDATION_FAILED, 잘못된 커서와 다른 목록의 커서는 400 INVALID_CURSOR다")
        void rejectsQuery() throws Exception {
            for (String query : List.of("limit=0", "limit=101", "limit=", "limit=1&limit=1", "cursor=a&cursor=b", "limit=0&cursor=!!!")) {
                f.assertError(list(me, query), 400, "VALIDATION_FAILED");
            }
            f.follow(me, f.member(), true);
            f.follow(me, f.member(), true);
            f.block(me, f.member());
            f.block(me, f.member());
            String blocksCursor = f.body(f.send("GET", "/me/blocks?limit=1", f.bearer(me), null)).get("nextCursor").asString();
            String mine = f.body(list(me, "limit=1")).get("nextCursor").asString();

            assertThat(list(me, "limit=1&cursor=" + mine).statusCode()).isEqualTo(200);
            f.assertError(list(me, "cursor=!!!"), 400, "INVALID_CURSOR");
            f.assertError(list(me, "limit=1&cursor=" + blocksCursor), 400, "INVALID_CURSOR");
            f.assertError(f.send("GET", "/me/close-friends?limit=0", null, null), 401, "AUTHENTICATION_REQUIRED");
        }
    }
}
