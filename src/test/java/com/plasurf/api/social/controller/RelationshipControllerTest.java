package com.plasurf.api.social.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
 * 관계 상태 조회, 팔로우 시작과 해제를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/social.md "프로필 관계 상태 조회", "팔로우 시작 또는 요청", "팔로우 해제", "관계 상태와 요청 처리"
 *       (plasurf-docs PR #18, #19 = 5497d3e), design/api/openapi/member/social.yaml getProfileRelationship, followProfile, unfollowProfile,
 *       policies/product-policy.md "팔로우와 차단 및 알림"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("관계 상태 조회, 팔로우 시작과 해제 API")
class RelationshipControllerTest {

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

    private HttpResponse<String> relationship(UUID target) throws Exception {
        return f.send("GET", "/profiles/" + target + "/relationship", f.bearer(me), null);
    }

    private HttpResponse<String> follow(UUID viewer, UUID target) throws Exception {
        return f.send("PUT", "/me/follows/" + target, f.bearer(viewer), null);
    }

    private HttpResponse<String> unfollow(UUID target) throws Exception {
        return f.send("DELETE", "/me/follows/" + target, f.bearer(me), null);
    }

    /** 숨김 대상 다섯 가지: 없는 프로필, 삭제된 프로필, 탈퇴 예약 계정, 진행 중인 노출 제한, 프로필 계정 둘 다 활성이지만 제한 중 */
    private Map<String, UUID> hiddenTargets() {
        UUID deleted = f.member();
        f.deleteProfile(deleted);
        UUID withdrawing = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
        UUID restricted = f.member();
        f.restrict(restricted, null);
        return Map.of("없는 프로필", UUID.randomUUID(), "삭제된 프로필", deleted, "탈퇴 예약 계정", withdrawing, "노출 제한", restricted);
    }

    @Nested
    @DisplayName("관계 상태 조회")
    class Relationship {

        @Test
        @DisplayName("관계가 없으면 none, requestId null, closeFriend false, blocked false이고 캐시 금지 헤더가 붙는다")
        void none() throws Exception {
            UUID target = f.member();

            HttpResponse<String> res = relationship(target);

            assertThat(res.statusCode()).isEqualTo(200);
            f.assertNoStore(res);
            JsonNode body = f.body(res);
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("follow", "requestId", "closeFriend", "blocked");
            assertThat(body.get("follow").asString()).isEqualTo("none");
            assertThat(body.get("requestId").isNull()).isTrue();
            assertThat(body.get("closeFriend").asBoolean()).isFalse();
            assertThat(body.get("blocked").asBoolean()).isFalse();
        }

        @Test
        @DisplayName("팔로우 중이면 following이고 친한 친구 지정이 있으면 closeFriend true다. 반대 방향 팔로우는 보지 않는다")
        void following() throws Exception {
            UUID plain = f.member();
            UUID close = f.member();
            UUID followsMe = f.member();
            f.follow(me, plain, false);
            f.follow(me, close, true);
            f.follow(followsMe, me, true);

            JsonNode plainBody = f.body(relationship(plain));
            JsonNode closeBody = f.body(relationship(close));
            JsonNode reverse = f.body(relationship(followsMe));

            assertThat(plainBody.get("follow").asString()).isEqualTo("following");
            assertThat(plainBody.get("closeFriend").asBoolean()).isFalse();
            assertThat(closeBody.get("follow").asString()).isEqualTo("following");
            assertThat(closeBody.get("closeFriend").asBoolean()).isTrue();
            assertThat(closeBody.get("requestId").isNull()).isTrue();
            assertThat(reverse.get("follow").asString()).isEqualTo("none");
            assertThat(reverse.get("closeFriend").asBoolean()).isFalse();
        }

        @Test
        @DisplayName("내가 보낸 대기 요청이 있으면 requested와 그 요청 ID다. 끝난 요청과 받은 요청은 보지 않는다")
        void requested() throws Exception {
            UUID target = f.privateMember();
            UUID pending = f.request(me, target, "PENDING");
            UUID rejectedOnly = f.privateMember();
            f.request(me, rejectedOnly, "REJECTED");
            UUID requestsMe = f.member();
            f.request(requestsMe, me, "PENDING");

            JsonNode body = f.body(relationship(target));
            JsonNode rejected = f.body(relationship(rejectedOnly));
            JsonNode received = f.body(relationship(requestsMe));

            assertThat(body.get("follow").asString()).isEqualTo("requested");
            assertThat(body.get("requestId").asString()).isEqualTo(pending.toString());
            assertThat(rejected.get("follow").asString()).isEqualTo("none");
            assertThat(rejected.get("requestId").isNull()).isTrue();
            assertThat(received.get("follow").asString()).isEqualTo("none");
            assertThat(received.get("requestId").isNull()).isTrue();
        }

        @Test
        @DisplayName("내가 차단했으면 blocked true, 대상만 나를 차단했으면 follow none, blocked false다")
        void blockDirection() throws Exception {
            UUID iBlocked = f.member();
            f.block(me, iBlocked);
            UUID blockedMe = f.member();
            f.block(blockedMe, me);
            // 차단은 관계를 정리하지만, 남아 있어도 차단 관계면 none으로 답하는지 본다(문서: 대상만 차단한 경우 follow none).
            f.follow(me, blockedMe, true);
            f.request(me, iBlocked, "PENDING");

            JsonNode mine = f.body(relationship(iBlocked));
            JsonNode theirs = f.body(relationship(blockedMe));

            assertThat(mine.get("blocked").asBoolean()).isTrue();
            assertThat(mine.get("follow").asString()).isEqualTo("none");
            assertThat(mine.get("requestId").isNull()).isTrue();
            assertThat(theirs.get("blocked").asBoolean()).isFalse();
            assertThat(theirs.get("follow").asString()).isEqualTo("none");
            assertThat(theirs.get("closeFriend").asBoolean()).isFalse();
        }

        @Test
        @DisplayName("대상이 없거나 삭제, 계정 비활성, 노출 제한이면 404다. 끝난 노출 제한은 200이다")
        void hiddenTarget() throws Exception {
            UUID released = f.member();
            f.restrict(released, NOW.minusSeconds(60));

            for (Map.Entry<String, UUID> target : hiddenTargets().entrySet()) {
                HttpResponse<String> res = relationship(target.getValue());
                assertThat(res.statusCode()).as(target.getKey()).isEqualTo(404);
                f.assertError(res, 404, "NOT_FOUND");
            }
            assertThat(relationship(released).statusCode()).isEqualTo(200);
        }

        @Test
        @DisplayName("자기 자신이면 403 FORBIDDEN이다")
        void self() throws Exception {
            f.assertError(relationship(me), 403, "FORBIDDEN");
        }

        @Test
        @DisplayName("토큰이 없으면 401, 경로 ID가 UUID가 아니면 400 VALIDATION_FAILED, 토큰 프로필이 삭제됐으면 409 PROFILE_UNAVAILABLE")
        void memberRules() throws Exception {
            UUID target = f.member();
            UUID deletedMe = f.profile(jdbc.queryForObject("SELECT account_id FROM profiles WHERE id = ?", UUID.class, me), "PUBLIC");
            String deletedToken = f.bearer(deletedMe);
            f.deleteProfile(deletedMe);

            f.assertError(f.send("GET", "/profiles/" + target + "/relationship", null, null), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(f.send("GET", "/profiles/not-a-uuid/relationship", null, null), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(f.send("GET", "/profiles/not-a-uuid/relationship", f.bearer(me), null), 400, "VALIDATION_FAILED");
            f.assertError(f.send("GET", "/profiles/" + target + "/relationship", deletedToken, null), 409, "PROFILE_UNAVAILABLE");
        }

        @Test
        @DisplayName("두 번 조회해도 결과가 같고 관계를 바꾸지 않는다")
        void readOnly() throws Exception {
            UUID target = f.privateMember();
            f.request(me, target, "PENDING");

            String first = relationship(target).body();
            String second = relationship(target).body();

            assertThat(second).isEqualTo(first);
            assertThat(f.requests(me, target, "PENDING")).isEqualTo(1);
            assertThat(f.allNotifications()).isZero();
        }
    }

    @Nested
    @DisplayName("팔로우 시작")
    class Follow {

        @Test
        @DisplayName("공개 대상은 following, requestId null이고 follows 행과 대상의 새 팔로워 알림 하나가 생긴다")
        void publicTarget() throws Exception {
            UUID target = f.member();

            HttpResponse<String> res = follow(me, target);

            assertThat(res.statusCode()).isEqualTo(200);
            f.assertNoStore(res);
            JsonNode body = f.body(res);
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("follow", "requestId");
            assertThat(body.get("follow").asString()).isEqualTo("following");
            assertThat(body.get("requestId").isNull()).isTrue();
            assertThat(f.following(me, target)).isTrue();
            assertThat(f.followRow(me, target).get("close_friend_at")).isNull();
            List<Map<String, Object>> received = f.notificationsOf(target);
            assertThat(received).hasSize(1);
            assertThat(received.getFirst().get("kind")).isEqualTo("FOLLOWER_ADDED");
            assertThat(received.getFirst().get("actor_profile_id")).isEqualTo(me);
            assertThat(received.getFirst().get("follow_request_id")).isNull();
            assertThat(received.getFirst().get("read_at")).isNull();
            assertThat(((java.sql.Timestamp) received.getFirst().get("created_at")).toInstant()).isEqualTo(NOW);
            assertThat(f.notificationsOf(me)).isEmpty();
            assertThat(f.requests(me, target, "PENDING")).isZero();
        }

        @Test
        @DisplayName("비공개 대상은 requested와 새 요청 ID이고, PENDING 요청 하나와 대상의 요청 알림 하나(관련 요청 연결)가 생긴다. 팔로우는 아직 없다")
        void privateTarget() throws Exception {
            UUID target = f.privateMember();

            HttpResponse<String> res = follow(me, target);

            assertThat(res.statusCode()).isEqualTo(200);
            JsonNode body = f.body(res);
            assertThat(body.get("follow").asString()).isEqualTo("requested");
            UUID requestId = UUID.fromString(body.get("requestId").asString());
            Map<String, Object> row = f.requestRow(requestId);
            assertThat(row.get("status")).isEqualTo("PENDING");
            assertThat(row.get("resolved_at")).isNull();
            assertThat(f.following(me, target)).isFalse();
            List<Map<String, Object>> received = f.notificationsOf(target);
            assertThat(received).hasSize(1);
            assertThat(received.getFirst().get("kind")).isEqualTo("FOLLOW_REQUEST_RECEIVED");
            assertThat(received.getFirst().get("actor_profile_id")).isEqualTo(me);
            assertThat(received.getFirst().get("follow_request_id")).isEqualTo(requestId);
            assertThat(f.body(relationship(target)).get("requestId").asString()).isEqualTo(requestId.toString());
        }

        @Test
        @DisplayName("이미 팔로우 중이면 같은 결과이고 알림을 다시 만들지 않으며 친한 친구 지정과 성립 시각을 그대로 둔다")
        void alreadyFollowing() throws Exception {
            UUID target = f.member();
            UUID privateTarget = f.privateMember();
            f.follow(me, target, true);
            f.follow(me, privateTarget, false);
            Map<String, Object> before = f.followRow(me, target);

            JsonNode body = f.body(follow(me, target));
            JsonNode privateBody = f.body(follow(me, privateTarget));

            assertThat(body.get("follow").asString()).isEqualTo("following");
            assertThat(body.get("requestId").isNull()).isTrue();
            assertThat(privateBody.get("follow").asString()).as("비공개 대상도 이미 팔로우 중이면 요청을 만들지 않는다").isEqualTo("following");
            assertThat(f.followRow(me, target)).isEqualTo(before);
            assertThat(f.requests(me, privateTarget, "PENDING")).isZero();
            assertThat(f.allNotifications()).isZero();
        }

        @Test
        @DisplayName("공개 대상을 두 번 팔로우하면 두 번째도 following이고 알림은 하나다")
        void repeatPublic() throws Exception {
            UUID target = f.member();

            follow(me, target);
            HttpResponse<String> second = follow(me, target);

            assertThat(f.body(second).get("follow").asString()).isEqualTo("following");
            assertThat(f.notificationsOf(target)).hasSize(1);
        }

        @Test
        @DisplayName("비공개 대상에 두 번 요청하면 두 번째도 같은 요청 ID이고 요청과 알림은 하나다")
        void repeatPrivate() throws Exception {
            UUID target = f.privateMember();

            String first = f.body(follow(me, target)).get("requestId").asString();
            JsonNode second = f.body(follow(me, target));

            assertThat(second.get("follow").asString()).isEqualTo("requested");
            assertThat(second.get("requestId").asString()).isEqualTo(first);
            assertThat(f.requests(me, target, "PENDING")).isEqualTo(1);
            assertThat(f.notificationsOf(target)).hasSize(1);
        }

        @Test
        @DisplayName("이전 요청이 거절되거나 취소됐으면 새 대기 요청과 알림을 만든다")
        void requestAgainAfterResolved() throws Exception {
            UUID target = f.privateMember();
            UUID rejected = f.request(me, target, "REJECTED");
            f.request(me, target, "CANCELED");

            JsonNode body = f.body(follow(me, target));

            assertThat(body.get("follow").asString()).isEqualTo("requested");
            assertThat(body.get("requestId").asString()).isNotEqualTo(rejected.toString());
            assertThat(f.requests(me, target, "PENDING")).isEqualTo(1);
            assertThat(f.notificationsOf(target)).hasSize(1);
        }

        @Test
        @DisplayName("상대가 나를 팔로우하고 있어도 내 방향의 팔로우를 새로 만든다(방향이 있는 관계)")
        void reverseFollowDoesNotCount() throws Exception {
            UUID target = f.member();
            f.follow(target, me, false);

            JsonNode body = f.body(follow(me, target));

            assertThat(body.get("follow").asString()).isEqualTo("following");
            assertThat(f.following(me, target)).isTrue();
            assertThat(f.notificationsOf(target)).hasSize(1);
        }

        @Test
        @DisplayName("어느 방향이든 차단이 있으면 403 FORBIDDEN이고 관계와 알림을 만들지 않는다")
        void blocked() throws Exception {
            UUID iBlocked = f.member();
            f.block(me, iBlocked);
            UUID blockedMe = f.privateMember();
            f.block(blockedMe, me);

            f.assertError(follow(me, iBlocked), 403, "FORBIDDEN");
            f.assertError(follow(me, blockedMe), 403, "FORBIDDEN");

            assertThat(f.following(me, iBlocked)).isFalse();
            assertThat(f.requests(me, blockedMe, "PENDING")).isZero();
            assertThat(f.allNotifications()).isZero();
        }

        @Test
        @DisplayName("자기 자신이면 403 FORBIDDEN이다")
        void self() throws Exception {
            f.assertError(follow(me, me), 403, "FORBIDDEN");
            assertThat(f.allNotifications()).isZero();
        }

        @Test
        @DisplayName("대상이 없거나 삭제, 계정 비활성, 노출 제한이면 404이고 아무것도 만들지 않는다")
        void hiddenTarget() throws Exception {
            for (Map.Entry<String, UUID> target : hiddenTargets().entrySet()) {
                HttpResponse<String> res = follow(me, target.getValue());
                assertThat(res.statusCode()).as(target.getKey()).isEqualTo(404);
                f.assertError(res, 404, "NOT_FOUND");
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM follows", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM follow_requests", Long.class)).isZero();
            assertThat(f.allNotifications()).isZero();
        }

        @Test
        @DisplayName("숨김 대상이 나를 차단했어도 404다(숨김 확인이 차단 확인보다 먼저)")
        void hiddenBeforeBlocked() throws Exception {
            UUID restricted = f.member();
            f.restrict(restricted, null);
            f.block(restricted, me);

            f.assertError(follow(me, restricted), 404, "NOT_FOUND");
        }

        @Test
        @DisplayName("토큰이 없으면 경로 ID가 잘못돼도 401이다")
        void requiresMember() throws Exception {
            f.assertError(f.send("PUT", "/me/follows/" + f.member(), null, null), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(f.send("PUT", "/me/follows/xyz", null, null), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(f.send("PUT", "/me/follows/xyz", f.bearer(me), null), 400, "VALIDATION_FAILED");
        }

        /**
         * 동시에 같은 공개 대상을 팔로우해도 follows 행과 새 팔로워 알림은 하나다. 모두 200 following이다.
         * 가설: 두 프로필 잠금과 ON CONFLICT 중 하나라도 있으면 중복이 막히고, 알림은 새로 만든 쪽만 만든다.
         */
        @Test
        @DisplayName("같은 공개 대상을 8번 동시에 팔로우해도 모두 200 following이고 팔로우와 알림은 하나다")
        void concurrentPublic() throws Exception {
            UUID target = f.member();

            List<HttpResponse<String>> responses = concurrently(8, () -> follow(me, target));

            assertThat(responses).allSatisfy(res -> assertThat(res.statusCode()).isEqualTo(200));
            assertThat(responses).allSatisfy(res -> assertThat(f.body(res).get("follow").asString()).isEqualTo("following"));
            assertThat(f.following(me, target)).isTrue();
            assertThat(f.notificationsOf(target)).hasSize(1);
        }

        @Test
        @DisplayName("같은 비공개 대상에 8번 동시에 요청해도 모두 200 requested와 같은 요청 ID이고 대기 요청과 알림은 하나다")
        void concurrentPrivate() throws Exception {
            UUID target = f.privateMember();

            List<HttpResponse<String>> responses = concurrently(8, () -> follow(me, target));

            assertThat(responses).allSatisfy(res -> assertThat(res.statusCode()).isEqualTo(200));
            Set<String> ids = new HashSet<>();
            responses.forEach(res -> ids.add(f.body(res).get("requestId").asString()));
            assertThat(ids).hasSize(1);
            assertThat(f.requests(me, target, "PENDING")).isEqualTo(1);
            assertThat(f.notificationsOf(target)).hasSize(1);
        }

        @Test
        @DisplayName("두 프로필이 서로를 동시에 팔로우해도 교착 없이 두 방향 모두 성립하고 알림은 하나씩이다")
        void concurrentBothWays() throws Exception {
            UUID other = f.member();
            ExecutorService pool = Executors.newFixedThreadPool(8);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                boolean mine = i % 2 == 0;
                futures.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return mine ? follow(me, other) : follow(other, me);
                }));
            }
            start.countDown();
            for (Future<HttpResponse<String>> future : futures) {
                assertThat(future.get(30, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            }
            pool.shutdown();

            assertThat(f.following(me, other)).isTrue();
            assertThat(f.following(other, me)).isTrue();
            assertThat(f.notificationsOf(other)).hasSize(1);
            assertThat(f.notificationsOf(me)).hasSize(1);
        }
    }

    @Nested
    @DisplayName("팔로우 해제")
    class Unfollow {

        @Test
        @DisplayName("팔로우와 같은 방향의 친한 친구 지정을 지우고 204다. 반대 방향 팔로우는 그대로다. 알림은 없다")
        void removesFollowAndCloseFriend() throws Exception {
            UUID target = f.member();
            f.follow(me, target, true);
            f.follow(target, me, true);

            HttpResponse<String> res = unfollow(target);

            assertThat(res.statusCode()).isEqualTo(204);
            f.assertNoStore(res);
            assertThat(res.body()).isEmpty();
            assertThat(f.following(me, target)).isFalse();
            assertThat(f.following(target, me)).isTrue();
            assertThat(f.followRow(target, me).get("close_friend_at")).isNotNull();
            assertThat(f.allNotifications()).isZero();
        }

        @Test
        @DisplayName("다시 팔로우해도 이전 친한 친구 지정은 돌아오지 않는다")
        void refollowDoesNotRestoreCloseFriend() throws Exception {
            UUID target = f.member();
            f.follow(me, target, true);

            unfollow(target);
            follow(me, target);

            assertThat(f.followRow(me, target).get("close_friend_at")).isNull();
            assertThat(f.body(relationship(target)).get("closeFriend").asBoolean()).isFalse();
        }

        @Test
        @DisplayName("팔로우가 없어도 204다. 대기 요청은 취소하지 않는다")
        void keepsPendingRequest() throws Exception {
            UUID target = f.privateMember();
            UUID pending = f.request(me, target, "PENDING");

            HttpResponse<String> res = unfollow(target);

            assertThat(res.statusCode()).isEqualTo(204);
            assertThat(f.requestRow(pending).get("status")).isEqualTo("PENDING");
            assertThat(f.body(relationship(target)).get("follow").asString()).isEqualTo("requested");
        }

        @Test
        @DisplayName("차단 관계여도 204다")
        void blocked() throws Exception {
            UUID blockedMe = f.member();
            f.block(blockedMe, me);
            UUID iBlocked = f.member();
            f.block(me, iBlocked);

            assertThat(unfollow(blockedMe).statusCode()).isEqualTo(204);
            assertThat(unfollow(iBlocked).statusCode()).isEqualTo(204);
        }

        @Test
        @DisplayName("자기 자신이면 403, 대상이 없거나 숨김이면 404다")
        void selfAndHidden() throws Exception {
            f.assertError(unfollow(me), 403, "FORBIDDEN");
            for (Map.Entry<String, UUID> target : hiddenTargets().entrySet()) {
                HttpResponse<String> res = unfollow(target.getValue());
                assertThat(res.statusCode()).as(target.getKey()).isEqualTo(404);
                f.assertError(res, 404, "NOT_FOUND");
            }
        }

        @Test
        @DisplayName("토큰이 없으면 401이다")
        void requiresMember() throws Exception {
            f.assertError(f.send("DELETE", "/me/follows/" + f.member(), null, null), 401, "AUTHENTICATION_REQUIRED");
        }
    }

    private List<HttpResponse<String>> concurrently(int count, java.util.concurrent.Callable<HttpResponse<String>> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            futures.add(pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return call.call();
            }));
        }
        start.countDown();
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (Future<HttpResponse<String>> future : futures) {
            responses.add(future.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();
        return responses;
    }
}
