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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * 차단 목록, 차단, 차단 해제를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/social.md "차단한 프로필 목록 조회", "프로필 차단", "프로필 차단 해제", "대상 확인과 반복 요청", "목록"
 *       (plasurf-docs PR #18, #19 = 5497d3e, #21), design/data-model.md "profile_blocks"(두 프로필에 같은 순서로 잠금),
 *       design/api/openapi/member/social.yaml listBlockedProfiles, blockProfile, unblockProfile, policies/product-policy.md "차단과 해제"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("차단 목록, 차단, 해제 API")
class BlocksControllerTest {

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

    private HttpResponse<String> block(UUID blocker, UUID target) throws Exception {
        return f.send("PUT", "/me/blocks/" + target, f.bearer(blocker), null);
    }

    private HttpResponse<String> unblock(UUID target) throws Exception {
        return f.send("DELETE", "/me/blocks/" + target, f.bearer(me), null);
    }

    private HttpResponse<String> list(String query) throws Exception {
        return f.send("GET", "/me/blocks" + (query.isEmpty() ? "" : "?" + query), f.bearer(me), null);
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

    /** 두 프로필 사이에 팔로우나 대기 요청이 하나라도 남아 있는지(방향 무관) */
    private boolean relationLeft(UUID a, UUID b) {
        Long count = jdbc.queryForObject("SELECT (SELECT count(*) FROM follows WHERE (follower_profile_id = ? AND followed_profile_id = ?) "
                + "OR (follower_profile_id = ? AND followed_profile_id = ?)) + (SELECT count(*) FROM follow_requests WHERE status = 'PENDING' "
                + "AND ((requester_profile_id = ? AND target_profile_id = ?) OR (requester_profile_id = ? AND target_profile_id = ?)))",
                Long.class, a, b, b, a, a, b, b, a);
        return count != null && count > 0;
    }

    @Nested
    @DisplayName("차단")
    class Block {

        @Test
        @DisplayName("차단 행을 지금 시각으로 넣고 두 방향의 팔로우와 친한 친구 지정을 지운다. 204이고 알림은 없다")
        void removesFollowsBothWays() throws Exception {
            UUID target = f.member();
            f.follow(me, target, true);
            f.follow(target, me, true);
            UUID other = f.member();
            f.follow(me, other, true);
            f.follow(other, target, false);

            HttpResponse<String> res = block(me, target);

            assertThat(res.statusCode()).isEqualTo(204);
            f.assertNoStore(res);
            assertThat(res.body()).isEmpty();
            assertThat(f.blocking(me, target)).isTrue();
            assertThat(f.blocking(target, me)).isFalse();
            assertThat(f.blockedAt(me, target)).isEqualTo(NOW);
            assertThat(f.following(me, target)).isFalse();
            assertThat(f.following(target, me)).isFalse();
            assertThat(f.following(me, other)).as("다른 관계는 그대로").isTrue();
            assertThat(f.following(other, target)).isTrue();
            assertThat(f.allNotifications()).isZero();
        }

        @Test
        @DisplayName("두 방향의 대기 요청을 cancelled와 끝난 시각으로 바꾼다. 끝난 요청과 다른 사람의 요청은 그대로다")
        void cancelsPendingBothWays() throws Exception {
            UUID target = f.privateMember();
            setPrivate(me);
            UUID mine = f.request(me, target, "PENDING");
            UUID theirs = f.request(target, me, "PENDING");
            UUID rejected = f.request(me, target, "REJECTED");
            UUID other = f.request(f.member(), target, "PENDING");

            block(me, target);

            for (UUID request : List.of(mine, theirs)) {
                Map<String, Object> row = f.requestRow(request);
                assertThat(row.get("status")).isEqualTo("CANCELED");
                assertThat(((Timestamp) row.get("resolved_at")).toInstant()).isEqualTo(NOW);
            }
            assertThat(f.requestRow(rejected).get("status")).isEqualTo("REJECTED");
            assertThat(((Timestamp) f.requestRow(rejected).get("resolved_at")).toInstant()).isEqualTo(NOW.minusSeconds(3600));
            assertThat(f.requestRow(other).get("status")).isEqualTo("PENDING");
        }

        @Test
        @DisplayName("이미 받은 요청 알림은 남고 followRequestId와 actor는 null이 된다. 요청 목록에서도 빠지고 결정은 404다")
        void notificationAfterBlock() throws Exception {
            setPrivate(me);
            UUID requester = f.member();
            UUID request = f.request(requester, me, "PENDING");
            UUID notification = f.notification(me, requester, "FOLLOW_REQUEST_RECEIVED", request, null);

            block(me, requester);

            JsonNode items = f.body(f.send("GET", "/me/notifications", f.bearer(me), null)).get("items");
            assertThat(ids(items)).containsExactly(notification.toString());
            assertThat(items.get(0).get("followRequestId").isNull()).isTrue();
            assertThat(items.get(0).get("actor").isNull()).isTrue();
            assertThat(f.body(f.send("GET", "/me/follow-requests?direction=received", f.bearer(me), null)).get("items").size()).isZero();
            HttpResponse<String> approve = f.send("POST", "/me/follow-requests/" + request + "/decisions", f.bearer(me), "{\"decision\":\"approve\"}");
            f.assertError(approve, 404, "NOT_FOUND");
        }

        @Test
        @DisplayName("차단한 쪽에서 보는 관계 상태는 blocked true, 차단당한 쪽은 none과 blocked false이고 양쪽 다 팔로우는 403이다")
        void afterBlock() throws Exception {
            UUID target = f.member();
            f.follow(target, me, false);

            block(me, target);

            JsonNode mine = f.body(f.send("GET", "/profiles/" + target + "/relationship", f.bearer(me), null));
            JsonNode theirs = f.body(f.send("GET", "/profiles/" + me + "/relationship", f.bearer(target), null));
            assertThat(mine.get("blocked").asBoolean()).isTrue();
            assertThat(theirs.get("blocked").asBoolean()).isFalse();
            assertThat(theirs.get("follow").asString()).isEqualTo("none");
            f.assertError(f.send("PUT", "/me/follows/" + target, f.bearer(me), null), 403, "FORBIDDEN");
            f.assertError(f.send("PUT", "/me/follows/" + me, f.bearer(target), null), 403, "FORBIDDEN");
        }

        @Test
        @DisplayName("이미 차단했으면 204이고 처음 차단 시각을 유지한다. 상대가 먼저 나를 차단했어도 내 차단을 넣을 수 있다")
        void repeatAndMutual() throws Exception {
            UUID target = f.member();
            Instant first = NOW.minusSeconds(3600);
            f.block(me, target, first);
            UUID blockedMe = f.member();
            f.block(blockedMe, me);

            assertThat(block(me, target).statusCode()).isEqualTo(204);
            assertThat(block(me, blockedMe).statusCode()).isEqualTo(204);

            assertThat(f.blockedAt(me, target)).isEqualTo(first);
            assertThat(f.blocking(me, blockedMe)).isTrue();
            assertThat(f.blocking(blockedMe, me)).isTrue();
        }

        @Test
        @DisplayName("자기 자신이면 403, 대상이 없거나 삭제, 계정 비활성, 노출 제한이면 404이고 아무것도 바꾸지 않는다")
        void selfAndHidden() throws Exception {
            UUID deleted = f.member();
            f.deleteProfile(deleted);
            UUID withdrawing = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
            UUID restricted = f.member();
            f.follow(me, restricted, false);
            f.restrict(restricted, null);

            f.assertError(block(me, me), 403, "FORBIDDEN");
            for (UUID hidden : List.of(UUID.randomUUID(), deleted, withdrawing, restricted)) {
                f.assertError(block(me, hidden), 404, "NOT_FOUND");
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM profile_blocks", Long.class)).isZero();
            assertThat(f.following(me, restricted)).isTrue();
        }

        @Test
        @DisplayName("토큰이 없으면 경로 ID가 잘못돼도 401, 토큰이 있고 경로 ID가 UUID가 아니면 400이다")
        void memberRules() throws Exception {
            f.assertError(f.send("PUT", "/me/blocks/xyz", null, null), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(f.send("PUT", "/me/blocks/xyz", f.bearer(me), null), 400, "VALIDATION_FAILED");
        }

        private void setPrivate(UUID profile) {
            f.setVisibility(profile, "PRIVATE");
        }
    }

    @Nested
    @DisplayName("해제")
    class Unblock {

        @Test
        @DisplayName("내가 건 차단만 지우고 상대가 건 차단은 그대로다. 이전 관계는 돌아오지 않는다. 204이고 알림은 없다")
        void removesOnlyMine() throws Exception {
            UUID target = f.member();
            f.follow(me, target, true);
            f.follow(target, me, false);
            block(me, target);
            f.block(target, me);

            HttpResponse<String> res = unblock(target);

            assertThat(res.statusCode()).isEqualTo(204);
            f.assertNoStore(res);
            assertThat(f.blocking(me, target)).isFalse();
            assertThat(f.blocking(target, me)).isTrue();
            assertThat(f.following(me, target)).isFalse();
            assertThat(f.following(target, me)).isFalse();
            assertThat(f.allNotifications()).isZero();
        }

        @Test
        @DisplayName("해제 뒤 다시 팔로우할 수 있고 친한 친구 지정은 돌아오지 않는다")
        void followAgain() throws Exception {
            UUID target = f.member();
            f.follow(me, target, true);
            block(me, target);

            unblock(target);
            HttpResponse<String> follow = f.send("PUT", "/me/follows/" + target, f.bearer(me), null);

            assertThat(f.body(follow).get("follow").asString()).isEqualTo("following");
            assertThat(f.followRow(me, target).get("close_friend_at")).isNull();
        }

        @Test
        @DisplayName("차단 목록에 보이는 대상이면 노출 제한 중이거나 계정이 비활성이어도 해제하고 204다(plasurf-docs PR #23)")
        void hiddenButListed() throws Exception {
            UUID restricted = f.member();
            f.block(me, restricted);
            f.restrict(restricted, null);
            UUID withdrawing = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
            f.block(me, withdrawing);

            for (UUID target : List.of(restricted, withdrawing)) {
                HttpResponse<String> res = unblock(target);

                assertThat(res.statusCode()).isEqualTo(204);
                f.assertNoStore(res);
                assertThat(f.blocking(me, target)).isFalse();
            }
            assertThat(f.body(list("")).get("items").size()).isZero();
        }

        @Test
        @DisplayName("차단이 없어도 204다. 자기 자신이면 403, 대상이 없거나 삭제된 프로필이면 404이고 차단 행은 그대로다")
        void edges() throws Exception {
            UUID deleted = f.member();
            f.block(me, deleted);
            f.deleteProfile(deleted);

            assertThat(unblock(f.member()).statusCode()).isEqualTo(204);
            f.assertError(unblock(me), 403, "FORBIDDEN");
            f.assertError(unblock(deleted), 404, "NOT_FOUND");
            f.assertError(unblock(UUID.randomUUID()), 404, "NOT_FOUND");
            assertThat(f.blocking(me, deleted)).isTrue();
        }
    }

    @Nested
    @DisplayName("목록")
    class ListBlocks {

        @Test
        @DisplayName("내가 차단한 삭제되지 않은 프로필을 ProfileRef로 보여 준다. 탈퇴 예약, 노출 제한, 나를 차단한 상대도 포함하고 나를 차단만 한 상대는 없다")
        void items() throws Exception {
            UUID plain = f.member();
            UUID media = f.media(plain);
            UUID withdrawing = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
            UUID restricted = f.member();
            f.restrict(restricted, null);
            UUID mutual = f.member();
            UUID deleted = f.member();
            f.block(me, plain, NOW);
            f.block(me, withdrawing, NOW.minusSeconds(1));
            f.block(me, restricted, NOW.minusSeconds(2));
            f.block(me, mutual, NOW.minusSeconds(3));
            f.block(mutual, me);
            f.block(me, deleted, NOW.minusSeconds(4));
            f.deleteProfile(deleted);
            f.block(f.member(), me);

            HttpResponse<String> res = list("");

            assertThat(res.statusCode()).isEqualTo(200);
            f.assertNoStore(res);
            JsonNode body = f.body(res);
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
            assertThat(ids(body.get("items"))).containsExactly(plain.toString(), withdrawing.toString(), restricted.toString(), mutual.toString());
            JsonNode first = body.get("items").get(0);
            assertThat(first.propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo");
            assertThat(first.get("photo").get("id").asString()).isEqualTo(media.toString());
        }

        @Test
        @DisplayName("차단 시각 내림차순, 같으면 프로필 ID 내림차순이고 limit 2로 끝까지 넘기면 중복과 누락이 없다")
        void ordersAndPages() throws Exception {
            List<UUID> expected = List.of(memberWithId(id(9)), memberWithId(id(5)), memberWithId(id(4)), memberWithId(id(3)), memberWithId(id(7)));
            f.block(me, id(9), NOW);
            f.block(me, id(3), NOW.minusSeconds(60));
            f.block(me, id(5), NOW.minusSeconds(60));
            f.block(me, id(4), NOW.minusSeconds(60));
            f.block(me, id(7), NOW.minusSeconds(120));

            List<String> seen = new ArrayList<>();
            List<Integer> sizes = new ArrayList<>();
            String cursor = null;
            do {
                JsonNode body = f.body(list("limit=2" + (cursor == null ? "" : "&cursor=" + cursor)));
                sizes.add(body.get("items").size());
                seen.addAll(ids(body.get("items")));
                cursor = body.get("nextCursor").isNull() ? null : body.get("nextCursor").asString();
            } while (cursor != null && sizes.size() < 10);

            assertThat(sizes).containsExactly(2, 2, 1);
            assertThat(seen).containsExactlyElementsOf(expected.stream().map(UUID::toString).toList());
        }

        @Test
        @DisplayName("limit 범위 밖, 같은 쿼리 여러 번은 400 VALIDATION_FAILED, 잘못된 커서와 다른 프로필의 커서는 400 INVALID_CURSOR다")
        void rejectsQuery() throws Exception {
            for (String query : List.of("limit=0", "limit=101", "limit=x", "limit=1&limit=1", "cursor=a&cursor=b", "limit=0&cursor=!!!")) {
                f.assertError(list(query), 400, "VALIDATION_FAILED");
            }
            f.block(me, f.member());
            f.block(me, f.member());
            String cursor = f.body(list("limit=1")).get("nextCursor").asString();
            UUID sibling = f.profile(jdbc.queryForObject("SELECT account_id FROM profiles WHERE id = ?", UUID.class, me), "PUBLIC");

            assertThat(list("limit=1&cursor=" + cursor).statusCode()).isEqualTo(200);
            f.assertError(list("cursor=!!!"), 400, "INVALID_CURSOR");
            f.assertError(f.send("GET", "/me/blocks?limit=1&cursor=" + cursor, f.bearer(sibling), null), 400, "INVALID_CURSOR");
            f.assertError(f.send("GET", "/me/blocks?limit=0", null, null), 401, "AUTHENTICATION_REQUIRED");
        }
    }

    /**
     * 차단과 관계 생성이 겹칠 때 두 프로필 잠금의 효과를 본다(G6-1에서 확인하지 못한 부분).
     * 가설: 잠금이 없으면 차단 전에 관계를 읽은 팔로우나 승인이 차단 뒤에 관계를 남긴다. 잠금이 있으면 어느 쪽이 먼저든 차단 관계에
     *       팔로우와 대기 요청이 남지 않는다. 경합은 확률적이라 서로 다른 짝 여러 개를 한꺼번에 돌린다.
     */
    @Nested
    @DisplayName("동시 처리")
    class Concurrency {

        private static final int PAIRS = 12;

        @Test
        @DisplayName("공개 대상의 팔로우와 대상의 차단이 동시에 오면, 팔로우는 200 following 또는 403이고 차단 관계에 팔로우가 남지 않는다")
        void blockVersusFollow() throws Exception {
            List<UUID[]> pairs = new ArrayList<>();
            List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < PAIRS; i++) {
                UUID follower = f.member();
                UUID target = f.member();
                pairs.add(new UUID[] {follower, target});
                String followToken = f.bearer(follower);
                String blockToken = f.bearer(target);
                calls.add(() -> f.send("PUT", "/me/follows/" + target, followToken, null));
                calls.add(() -> f.send("PUT", "/me/blocks/" + follower, blockToken, null));
            }

            List<HttpResponse<String>> responses = concurrently(calls);

            for (int i = 0; i < PAIRS; i++) {
                UUID[] pair = pairs.get(i);
                assertThat(responses.get(2 * i).statusCode()).isIn(200, 403);
                assertThat(responses.get(2 * i + 1).statusCode()).isEqualTo(204);
                assertThat(relationLeft(pair[0], pair[1])).as("짝 %d에 팔로우가 남음", i).isFalse();
            }
        }

        @Test
        @DisplayName("비공개 대상에 대한 요청과 대상의 차단이 동시에 오면 차단 관계에 대기 요청이 남지 않는다")
        void blockVersusRequest() throws Exception {
            List<UUID[]> pairs = new ArrayList<>();
            List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < PAIRS; i++) {
                UUID requester = f.member();
                UUID target = f.privateMember();
                pairs.add(new UUID[] {requester, target});
                String followToken = f.bearer(requester);
                String blockToken = f.bearer(target);
                calls.add(() -> f.send("PUT", "/me/follows/" + target, followToken, null));
                calls.add(() -> f.send("PUT", "/me/blocks/" + requester, blockToken, null));
            }

            List<HttpResponse<String>> responses = concurrently(calls);

            for (int i = 0; i < PAIRS; i++) {
                UUID[] pair = pairs.get(i);
                assertThat(responses.get(2 * i).statusCode()).isIn(200, 403);
                assertThat(relationLeft(pair[0], pair[1])).as("짝 %d에 대기 요청이 남음", i).isFalse();
            }
        }

        @Test
        @DisplayName("승인과 요청자의 차단이 동시에 오면, 승인은 200 또는 404이고 차단 관계에 팔로우와 대기 요청이 남지 않는다")
        void blockVersusApprove() throws Exception {
            List<UUID[]> pairs = new ArrayList<>();
            List<UUID> requests = new ArrayList<>();
            List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < PAIRS; i++) {
                UUID requester = f.member();
                UUID target = f.privateMember();
                UUID request = f.request(requester, target, "PENDING");
                pairs.add(new UUID[] {requester, target});
                requests.add(request);
                String approveToken = f.bearer(target);
                String blockToken = f.bearer(requester);
                calls.add(() -> f.send("POST", "/me/follow-requests/" + request + "/decisions", approveToken, "{\"decision\":\"approve\"}"));
                calls.add(() -> f.send("PUT", "/me/blocks/" + target, blockToken, null));
            }

            List<HttpResponse<String>> responses = concurrently(calls);

            for (int i = 0; i < PAIRS; i++) {
                UUID[] pair = pairs.get(i);
                int approve = responses.get(2 * i).statusCode();
                String status = (String) f.requestRow(requests.get(i)).get("status");
                assertThat(approve).isIn(200, 404);
                assertThat(status).as("승인이 먼저면 APPROVED, 차단이 먼저면 CANCELED").isEqualTo(approve == 200 ? "APPROVED" : "CANCELED");
                assertThat(relationLeft(pair[0], pair[1])).as("짝 %d에 팔로우가 남음", i).isFalse();
            }
        }
    }

    private List<HttpResponse<String>> concurrently(List<Callable<HttpResponse<String>>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        for (Callable<HttpResponse<String>> call : calls) {
            futures.add(pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return call.call();
            }));
        }
        start.countDown();
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (Future<HttpResponse<String>> future : futures) {
            responses.add(future.get(60, TimeUnit.SECONDS));
        }
        pool.shutdown();
        return responses;
    }
}
