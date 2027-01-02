package com.plasurf.api.social.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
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
 * 팔로우 요청 목록과 결정(승인, 거절, 취소)을 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/social.md "팔로우 요청 목록 조회", "팔로우 요청 승인·거절·취소", "관계 상태와 요청 처리", "목록"
 *       (plasurf-docs PR #18 = 2ce1fbc), design/api/openapi/member/social.yaml listFollowRequests, decideFollowRequest, FollowRequest,
 *       design/data-model.md "follow_requests", common.yaml InvalidPage
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("팔로우 요청 목록과 결정 API")
class FollowRequestsControllerTest {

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

    private HttpResponse<String> list(UUID viewer, String query) throws Exception {
        return f.send("GET", "/me/follow-requests" + (query.isEmpty() ? "" : "?" + query), f.bearer(viewer), null);
    }

    private HttpResponse<String> decide(UUID profile, UUID request, String decision) throws Exception {
        return f.send("POST", "/me/follow-requests/" + request + "/decisions", f.bearer(profile), "{\"decision\":\"" + decision + "\"}");
    }

    private static UUID id(int n) {
        return UUID.fromString("00000000-0000-7000-8000-%012d".formatted(n));
    }

    private static List<String> ids(JsonNode items) {
        List<String> ids = new ArrayList<>();
        items.forEach(item -> ids.add(item.get("id").asString()));
        return ids;
    }

    @Nested
    @DisplayName("요청 목록")
    class ListRequests {

        @Test
        @DisplayName("받은 요청은 나를 대상으로 한 대기 요청만, 보낸 요청은 내가 보낸 대기 요청만 보여 주고 캐시 금지 헤더가 붙는다")
        void byDirection() throws Exception {
            UUID requester = f.member();
            UUID target = f.privateMember();
            UUID received = f.request(requester, me, "PENDING");
            UUID sent = f.request(me, target, "PENDING");
            f.request(f.member(), me, "APPROVED");
            f.request(f.member(), me, "REJECTED");
            f.request(f.member(), me, "CANCELED");
            f.request(me, f.privateMember(), "CANCELED");
            f.request(f.member(), f.privateMember(), "PENDING");

            HttpResponse<String> receivedRes = list(me, "direction=received");
            HttpResponse<String> sentRes = list(me, "direction=sent");

            assertThat(receivedRes.statusCode()).isEqualTo(200);
            f.assertNoStore(receivedRes);
            JsonNode body = f.body(receivedRes);
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
            assertThat(ids(body.get("items"))).containsExactly(received.toString());
            assertThat(body.get("nextCursor").isNull()).isTrue();
            assertThat(ids(f.body(sentRes).get("items"))).containsExactly(sent.toString());
        }

        @Test
        @DisplayName("항목은 id, from, to(ProfileRef), status pending, createdAt이다")
        void itemShape() throws Exception {
            UUID requester = f.member();
            UUID media = f.media(requester);
            UUID request = f.request(requester, me, "PENDING");

            JsonNode item = f.body(list(me, "direction=received")).get("items").get(0);

            assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "from", "to", "status", "createdAt");
            assertThat(item.get("id").asString()).isEqualTo(request.toString());
            assertThat(item.get("status").asString()).isEqualTo("pending");
            assertThat(Instant.parse(item.get("createdAt").asString())).isEqualTo(NOW.minusSeconds(3600));
            JsonNode from = item.get("from");
            assertThat(from.propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo");
            assertThat(from.get("id").asString()).isEqualTo(requester.toString());
            assertThat(from.get("username").asString()).isEqualTo(SocialFixture.username(requester));
            assertThat(from.get("nickname").asString()).isEqualTo("닉" + SocialFixture.username(requester));
            assertThat(from.get("photo").get("id").asString()).isEqualTo(media.toString());
            assertThat(item.get("to").get("id").asString()).isEqualTo(me.toString());
            assertThat(item.get("to").get("photo").isNull()).isTrue();
        }

        @Test
        @DisplayName("상대를 지금 볼 수 없으면(삭제, 계정 비활성, 노출 제한, 어느 방향이든 차단) 목록에서 뺀다. 끝난 노출 제한은 보인다")
        void hidesUnseenCounterpart() throws Exception {
            UUID deleted = f.member();
            UUID withdrawing = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
            UUID restricted = f.member();
            f.restrict(restricted, null);
            UUID iBlocked = f.member();
            f.block(me, iBlocked);
            UUID blockedMe = f.member();
            f.block(blockedMe, me);
            UUID released = f.member();
            f.restrict(released, NOW.minusSeconds(60));
            for (UUID requester : List.of(deleted, withdrawing, restricted, iBlocked, blockedMe)) {
                f.request(requester, me, "PENDING");
            }
            f.deleteProfile(deleted);
            UUID visible = f.request(released, me, "PENDING");
            UUID sentHidden = f.privateMember();
            f.request(me, sentHidden, "PENDING");
            f.restrict(sentHidden, null);

            assertThat(ids(f.body(list(me, "direction=received")).get("items"))).containsExactly(visible.toString());
            assertThat(f.body(list(me, "direction=sent")).get("items").size()).isZero();
        }

        @Test
        @DisplayName("접수 시각 내림차순, 같으면 요청 ID 내림차순이다")
        void orders() throws Exception {
            UUID oldest = f.request(id(8), f.member(), me, "PENDING", NOW.minusSeconds(300));
            UUID tieLow = f.request(id(1), f.member(), me, "PENDING", NOW.minusSeconds(60));
            UUID tieHigh = f.request(id(2), f.member(), me, "PENDING", NOW.minusSeconds(60));
            UUID newest = f.request(id(3), f.member(), me, "PENDING", NOW);

            JsonNode items = f.body(list(me, "direction=received")).get("items");

            assertThat(ids(items)).containsExactly(newest.toString(), tieHigh.toString(), tieLow.toString(), oldest.toString());
        }

        @Test
        @DisplayName("limit 2로 끝까지 넘기면 같은 시각이 섞여 있어도 중복과 누락 없이 모두 나오고 마지막 nextCursor는 null이다")
        void pagesThrough() throws Exception {
            List<String> expected = List.of(
                    f.request(id(9), f.member(), me, "PENDING", NOW),
                    f.request(id(5), f.member(), me, "PENDING", NOW.minusSeconds(60)),
                    f.request(id(4), f.member(), me, "PENDING", NOW.minusSeconds(60)),
                    f.request(id(3), f.member(), me, "PENDING", NOW.minusSeconds(60)),
                    f.request(id(7), f.member(), me, "PENDING", NOW.minusSeconds(120))).stream().map(UUID::toString).toList();

            List<String> seen = new ArrayList<>();
            List<Integer> sizes = new ArrayList<>();
            String cursor = null;
            do {
                JsonNode body = f.body(list(me, "direction=received&limit=2" + (cursor == null ? "" : "&cursor=" + cursor)));
                sizes.add(body.get("items").size());
                seen.addAll(ids(body.get("items")));
                cursor = body.get("nextCursor").isNull() ? null : body.get("nextCursor").asString();
            } while (cursor != null && sizes.size() < 10);

            assertThat(sizes).containsExactly(2, 2, 1);
            assertThat(seen).containsExactlyElementsOf(expected);
        }

        @Test
        @DisplayName("direction이 없거나 빈 값, 정하지 않은 값, 대소문자가 다른 값이면 400 VALIDATION_FAILED다")
        void rejectsDirection() throws Exception {
            for (String query : List.of("", "direction=", "direction=all", "direction=RECEIVED", "direction=received,sent")) {
                f.assertError(list(me, query), 400, "VALIDATION_FAILED");
            }
        }

        @Test
        @DisplayName("같은 쿼리를 여러 번 보내면 400 VALIDATION_FAILED다. cursor 두 번도 INVALID_CURSOR가 아니다")
        void rejectsRepeatedQuery() throws Exception {
            for (String query : List.of("direction=received&direction=received", "direction=received&direction=sent",
                    "direction=received&limit=1&limit=1", "direction=received&cursor=a&cursor=b")) {
                f.assertError(list(me, query), 400, "VALIDATION_FAILED");
            }
        }

        @Test
        @DisplayName("limit이 0, 101, 정수가 아니거나 비어 있으면 400 VALIDATION_FAILED, 1과 100은 받는다")
        void limitBoundaries() throws Exception {
            for (String limit : List.of("0", "101", "abc", "")) {
                f.assertError(list(me, "direction=received&limit=" + limit), 400, "VALIDATION_FAILED");
            }
            assertThat(list(me, "direction=received&limit=1").statusCode()).isEqualTo(200);
            assertThat(list(me, "direction=received&limit=100").statusCode()).isEqualTo(200);
        }

        @Test
        @DisplayName("잘못된 커서, 다른 direction이나 다른 프로필의 커서는 400 INVALID_CURSOR다")
        void rejectsCursor() throws Exception {
            f.request(f.member(), me, "PENDING");
            f.request(f.member(), me, "PENDING");
            String cursor = f.body(list(me, "direction=received&limit=1")).get("nextCursor").asString();
            UUID sibling = f.profile(jdbc.queryForObject("SELECT account_id FROM profiles WHERE id = ?", UUID.class, me), "PUBLIC");
            String notJson = Base64.getUrlEncoder().withoutPadding().encodeToString("hello".getBytes());

            assertThat(list(me, "direction=received&limit=1&cursor=" + cursor).statusCode()).isEqualTo(200);
            f.assertError(list(me, "direction=sent&limit=1&cursor=" + cursor), 400, "INVALID_CURSOR");
            f.assertError(list(sibling, "direction=received&limit=1&cursor=" + cursor), 400, "INVALID_CURSOR");
            for (String bad : List.of("!!!", notJson, "")) {
                f.assertError(list(me, "direction=received&cursor=" + bad), 400, "INVALID_CURSOR");
            }
        }

        @Test
        @DisplayName("검사 순서는 401 → limit → direction → cursor다")
        void checkOrder() throws Exception {
            f.assertError(f.send("GET", "/me/follow-requests?direction=x&limit=0&cursor=!!!", null, null), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(list(me, "limit=0&cursor=!!!"), 400, "VALIDATION_FAILED");
            // limit이 맞고 direction이 틀리면 direction 오류(VALIDATION_FAILED)가 cursor 오류보다 먼저다.
            f.assertError(list(me, "direction=x&cursor=!!!"), 400, "VALIDATION_FAILED");
            f.assertError(list(me, "direction=sent&cursor=!!!"), 400, "INVALID_CURSOR");
        }
    }

    @Nested
    @DisplayName("요청 결정")
    class Decide {

        private UUID requester;
        private UUID request;

        @BeforeEach
        void pending() {
            requester = f.member();
            request = f.request(requester, me, "PENDING");
            f.notification(me, requester, "FOLLOW_REQUEST_RECEIVED", request, null);
        }

        @Test
        @DisplayName("수신자가 승인하면 approved인 FollowRequest이고, 팔로우가 성립하며 요청자에게 승인 알림 하나만 생긴다(대상에게 새 팔로워 알림 없음)")
        void approve() throws Exception {
            HttpResponse<String> res = decide(me, request, "approve");

            assertThat(res.statusCode()).isEqualTo(200);
            f.assertNoStore(res);
            JsonNode body = f.body(res);
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("id", "from", "to", "status", "createdAt");
            assertThat(body.get("id").asString()).isEqualTo(request.toString());
            assertThat(body.get("status").asString()).isEqualTo("approved");
            assertThat(body.get("from").get("id").asString()).isEqualTo(requester.toString());
            assertThat(body.get("to").get("id").asString()).isEqualTo(me.toString());
            Map<String, Object> row = f.requestRow(request);
            assertThat(row.get("status")).isEqualTo("APPROVED");
            assertThat(((Timestamp) row.get("resolved_at")).toInstant()).isEqualTo(NOW);
            assertThat(f.following(requester, me)).isTrue();
            assertThat(f.following(me, requester)).isFalse();
            List<Map<String, Object>> toRequester = f.notificationsOf(requester);
            assertThat(toRequester).hasSize(1);
            assertThat(toRequester.getFirst().get("kind")).isEqualTo("FOLLOW_REQUEST_APPROVED");
            assertThat(toRequester.getFirst().get("actor_profile_id")).isEqualTo(me);
            assertThat(toRequester.getFirst().get("follow_request_id")).isEqualTo(request);
            assertThat(f.notificationsOf(me)).as("받은 요청 알림만 남고 새 팔로워 알림은 없다").hasSize(1);
        }

        @Test
        @DisplayName("수신자가 거절하면 rejected이고 팔로우와 알림이 없다")
        void reject() throws Exception {
            HttpResponse<String> res = decide(me, request, "reject");

            assertThat(res.statusCode()).isEqualTo(200);
            assertThat(f.body(res).get("status").asString()).isEqualTo("rejected");
            assertThat(f.requestRow(request).get("status")).isEqualTo("REJECTED");
            assertThat(f.requestRow(request).get("resolved_at")).isNotNull();
            assertThat(f.following(requester, me)).isFalse();
            assertThat(f.allNotifications()).isEqualTo(1);
        }

        @Test
        @DisplayName("발신자가 취소하면 cancelled(DB CANCELED)이고 팔로우와 알림이 없다")
        void cancel() throws Exception {
            HttpResponse<String> res = decide(requester, request, "cancel");

            assertThat(res.statusCode()).isEqualTo(200);
            assertThat(f.body(res).get("status").asString()).isEqualTo("cancelled");
            assertThat(f.requestRow(request).get("status")).isEqualTo("CANCELED");
            assertThat(f.following(requester, me)).isFalse();
            assertThat(f.allNotifications()).isEqualTo(1);
        }

        @Test
        @DisplayName("승인 뒤 받은 요청 알림의 followRequestId는 null이 되고 관계 상태는 following이다")
        void afterApproval() throws Exception {
            decide(me, request, "approve");

            JsonNode notification = f.body(f.send("GET", "/me/notifications", f.bearer(me), null)).get("items").get(0);
            JsonNode relationship = f.body(f.send("GET", "/profiles/" + me + "/relationship", f.bearer(requester), null));

            assertThat(notification.get("followRequestId").isNull()).isTrue();
            assertThat(relationship.get("follow").asString()).isEqualTo("following");
            assertThat(relationship.get("requestId").isNull()).isTrue();
        }

        @Test
        @DisplayName("발신자가 승인이나 거절을, 수신자가 취소를 하면 403이고 요청은 그대로다")
        void wrongParty() throws Exception {
            f.assertError(decide(requester, request, "approve"), 403, "FORBIDDEN");
            f.assertError(decide(requester, request, "reject"), 403, "FORBIDDEN");
            f.assertError(decide(me, request, "cancel"), 403, "FORBIDDEN");

            assertThat(f.requestRow(request).get("status")).isEqualTo("PENDING");
            assertThat(f.following(requester, me)).isFalse();
        }

        @Test
        @DisplayName("요청의 당사자가 아닌 프로필은 세 결정 모두 403이다. 같은 계정의 다른 프로필도 마찬가지다")
        void stranger() throws Exception {
            UUID stranger = f.member();
            UUID sibling = f.profile(jdbc.queryForObject("SELECT account_id FROM profiles WHERE id = ?", UUID.class, me), "PUBLIC");

            for (String decision : List.of("approve", "reject", "cancel")) {
                f.assertError(decide(stranger, request, decision), 403, "FORBIDDEN");
                f.assertError(decide(sibling, request, decision), 403, "FORBIDDEN");
            }
            assertThat(f.requestRow(request).get("status")).isEqualTo("PENDING");
        }

        @Test
        @DisplayName("없는 요청은 404다")
        void missing() throws Exception {
            f.assertError(decide(me, UUID.randomUUID(), "approve"), 404, "NOT_FOUND");
        }

        @Test
        @DisplayName("다른 결정이 이미 끝났으면 409 FOLLOW_REQUEST_RESOLVED이고 상태와 끝난 시각은 그대로다")
        void otherDecisionResolved() throws Exception {
            UUID cancelled = f.request(f.member(), me, "CANCELED");
            UUID rejectedRequester = f.member();
            UUID rejected = f.request(rejectedRequester, me, "REJECTED");
            decide(me, request, "approve");
            Map<String, Object> approvedRow = f.requestRow(request);

            f.assertError(decide(me, request, "reject"), 409, "FOLLOW_REQUEST_RESOLVED");
            f.assertError(decide(requester, request, "cancel"), 409, "FOLLOW_REQUEST_RESOLVED");
            f.assertError(decide(me, cancelled, "approve"), 409, "FOLLOW_REQUEST_RESOLVED");
            f.assertError(decide(me, rejected, "approve"), 409, "FOLLOW_REQUEST_RESOLVED");
            f.assertError(decide(rejectedRequester, rejected, "cancel"), 409, "FOLLOW_REQUEST_RESOLVED");

            assertThat(f.requestRow(request)).isEqualTo(approvedRow);
            assertThat(f.requestRow(rejected).get("status")).isEqualTo("REJECTED");
            assertThat(f.following(rejectedRequester, me)).isFalse();
        }

        @Test
        @DisplayName("같은 결정을 다시 보내면 같은 결과(200)이고 팔로우와 알림을 다시 만들지 않으며 끝난 시각도 그대로다")
        void sameDecisionAgain() throws Exception {
            decide(me, request, "approve");
            Map<String, Object> row = f.requestRow(request);
            UUID cancelRequest = f.request(f.member(), f.privateMember(), "PENDING");
            UUID canceller = jdbc.queryForObject("SELECT requester_profile_id FROM follow_requests WHERE id = ?", UUID.class, cancelRequest);
            decide(canceller, cancelRequest, "cancel");

            HttpResponse<String> again = decide(me, request, "approve");
            HttpResponse<String> cancelAgain = decide(canceller, cancelRequest, "cancel");

            assertThat(again.statusCode()).isEqualTo(200);
            assertThat(f.body(again).get("status").asString()).isEqualTo("approved");
            assertThat(f.requestRow(request)).isEqualTo(row);
            assertThat(f.notificationsOf(requester)).hasSize(1);
            assertThat(cancelAgain.statusCode()).isEqualTo(200);
            assertThat(f.body(cancelAgain).get("status").asString()).isEqualTo("cancelled");
        }

        @Test
        @DisplayName("상대를 지금 볼 수 없으면(삭제, 계정 비활성, 노출 제한, 어느 방향이든 차단) 404이고 요청은 그대로다")
        void hiddenCounterpart() throws Exception {
            UUID deleted = f.member();
            UUID deletedRequest = f.request(deleted, me, "PENDING");
            f.deleteProfile(deleted);
            UUID withdrawing = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
            UUID withdrawingRequest = f.request(withdrawing, me, "PENDING");
            UUID restricted = f.member();
            UUID restrictedRequest = f.request(restricted, me, "PENDING");
            f.restrict(restricted, null);
            UUID blockedMe = f.member();
            UUID blockedRequest = f.request(blockedMe, me, "PENDING");
            f.block(me, blockedMe);
            UUID hiddenTarget = f.privateMember();
            UUID sentRequest = f.request(me, hiddenTarget, "PENDING");
            f.restrict(hiddenTarget, null);

            for (UUID hidden : List.of(deletedRequest, withdrawingRequest, restrictedRequest, blockedRequest)) {
                f.assertError(decide(me, hidden, "approve"), 404, "NOT_FOUND");
                f.assertError(decide(me, hidden, "reject"), 404, "NOT_FOUND");
                assertThat(f.requestRow(hidden).get("status")).isEqualTo("PENDING");
            }
            f.assertError(decide(me, sentRequest, "cancel"), 404, "NOT_FOUND");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM follows", Long.class)).isZero();
        }

        @Test
        @DisplayName("decision이 없거나 null, 정하지 않은 값, 대소문자가 다르거나 본문이 JSON이 아니면 400 VALIDATION_FAILED다")
        void rejectsBody() throws Exception {
            String path = "/me/follow-requests/" + request + "/decisions";
            for (String body : List.of("{}", "{\"decision\":null}", "{\"decision\":\"accept\"}", "{\"decision\":\"APPROVE\"}",
                    "{\"decision\":\"\"}", "not json", "")) {
                f.assertError(f.send("POST", path, f.bearer(me), body), 400, "VALIDATION_FAILED");
            }
            f.assertError(f.send("POST", "/me/follow-requests/xyz/decisions", f.bearer(me), "{\"decision\":\"approve\"}"), 400, "VALIDATION_FAILED");
            assertThat(f.requestRow(request).get("status")).isEqualTo("PENDING");
        }

        @Test
        @DisplayName("토큰이 없으면 본문이 잘못돼도 401이다")
        void requiresMember() throws Exception {
            f.assertError(f.send("POST", "/me/follow-requests/" + request + "/decisions", null, "{\"decision\":\"x\"}"), 401,
                    "AUTHENTICATION_REQUIRED");
        }

        /**
         * 가설: 상태를 PENDING일 때만 바꾸면 먼저 끝난 결정 하나만 남고 나머지는 409다.
         * 승인과 거절이 동시에 오면 둘 중 하나만 200이고, 승인이 이겼을 때만 팔로우와 승인 알림이 있다.
         */
        @Test
        @DisplayName("승인 4개와 거절 4개를 동시에 보내면 먼저 끝난 결정 하나만 남는다: 그 결정과 같은 쪽만 200, 다른 쪽은 409")
        void concurrentApproveAndReject() throws Exception {
            List<String> decisions = new ArrayList<>();
            List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String decision = i % 2 == 0 ? "approve" : "reject";
                decisions.add(decision);
                calls.add(() -> decide(me, request, decision));
            }

            List<HttpResponse<String>> responses = concurrently(calls);

            String status = (String) f.requestRow(request).get("status");
            String winner = status.equals("APPROVED") ? "approve" : "reject";
            assertThat(status).isIn("APPROVED", "REJECTED");
            for (int i = 0; i < 8; i++) {
                if (decisions.get(i).equals(winner)) {
                    assertThat(responses.get(i).statusCode()).isEqualTo(200);
                } else {
                    f.assertError(responses.get(i), 409, "FOLLOW_REQUEST_RESOLVED");
                }
            }
            assertThat(f.following(requester, me)).isEqualTo(winner.equals("approve"));
            assertThat(f.notificationsOf(requester)).hasSize(winner.equals("approve") ? 1 : 0);
        }

        @Test
        @DisplayName("승인 4개와 취소 4개를 동시에 보내도 먼저 끝난 결정 하나만 남는다")
        void concurrentApproveAndCancel() throws Exception {
            List<String> decisions = new ArrayList<>();
            List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                boolean approve = i % 2 == 0;
                decisions.add(approve ? "approve" : "cancel");
                calls.add(() -> approve ? decide(me, request, "approve") : decide(requester, request, "cancel"));
            }

            List<HttpResponse<String>> responses = concurrently(calls);

            String status = (String) f.requestRow(request).get("status");
            String winner = status.equals("APPROVED") ? "approve" : "cancel";
            assertThat(status).isIn("APPROVED", "CANCELED");
            for (int i = 0; i < 8; i++) {
                assertThat(responses.get(i).statusCode()).isEqualTo(decisions.get(i).equals(winner) ? 200 : 409);
            }
            assertThat(f.following(requester, me)).isEqualTo(winner.equals("approve"));
            assertThat(f.notificationsOf(requester)).hasSize(winner.equals("approve") ? 1 : 0);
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
            responses.add(future.get(30, TimeUnit.SECONDS));
        }
        pool.shutdown();
        return responses;
    }
}
