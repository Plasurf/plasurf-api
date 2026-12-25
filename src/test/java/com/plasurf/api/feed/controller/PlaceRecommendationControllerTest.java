package com.plasurf.api.feed.controller;

import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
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
 * 추천 장소 조회 API를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/feed-and-posts.md "추천 장소 조회", design/api/README.md "페이지 조회",
 *       design/api/openapi/member/posts-and-feeds.yaml listRecommendedPlaces
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("추천 장소 조회 API")
class PlaceRecommendationControllerTest {

    private static final String PATH = "/discovery/places";
    private static final String ROUTE = "GET /discovery/places";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private SocialFixture social;
    private PlaceFixture places;
    private UUID me;

    @BeforeEach
    void setUp() {
        social = new SocialFixture(port, jdbc, issuer);
        places = new PlaceFixture(jdbc);
        places.clear(social);
        me = social.member();
    }

    @AfterEach
    void tearDown() {
        places.clear(social);
    }

    @Test
    @DisplayName("저장이 5개 이상인 장소만 저장 수 내림차순, 같으면 ID 내림차순으로 준다. 오래된 저장도 센다")
    void thresholdAndOrder() throws Exception {
        saved(4, places.place("넷"));
        UUID first = places.place("다섯");
        saved(5, first);
        UUID second = places.place("다섯");
        saved(5, second);
        UUID old = places.place("오래된 저장");
        saved(6, old, NOW.minus(Duration.ofDays(365)));

        HttpResponse<String> res = social.send("GET", PATH, social.bearer(me), null);

        assertThat(res.statusCode()).isEqualTo(200);
        social.assertNoStore(res);
        JsonNode body = social.body(res);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
        assertThat(body.get("nextCursor").isNull()).isTrue();
        assertThat(ids(body)).containsExactlyElementsOf(
                Stream.concat(Stream.of(old), Stream.of(first, second).sorted(byIdDescending())).toList());
        assertThat(body.get("items").get(0).get("viewer").isNull()).isFalse();
    }

    /** 장소마다 셀 수 있는 저장 4개에 세면 안 되는 저장 하나를 더한다. 조건이 하나라도 빠지면 그 장소가 나온다. */
    @Test
    @DisplayName("비공개 프로필, 친한 친구 공개, 나만 보기, 탈퇴 예약, 노출 제한, 차단, 해제한 저장은 세지 않는다")
    void excludedSaves() throws Exception {
        UUID privateFriend = social.privateMember();
        social.follow(me, privateFriend, false);
        UUID closeFriend = social.member();
        social.follow(me, closeFriend, false);
        social.follow(closeFriend, me, true);
        UUID restricted = social.member();
        social.restrict(restricted, null);
        UUID blocker = social.member();
        social.block(blocker, me);
        UUID blocked = social.member();
        social.block(me, blocked);
        almost("비공개 프로필", privateFriend, "PUBLIC");
        almost("친한 친구 공개", closeFriend, "CLOSE_FRIENDS");
        almost("나만 보기", social.member(), "PRIVATE");
        almost("탈퇴 예약", social.profile(social.account("WITHDRAWAL_PENDING"), "PUBLIC"), "PUBLIC");
        almost("노출 제한", restricted, "PUBLIC");
        almost("나를 차단", blocker, "PUBLIC");
        almost("내가 차단", blocked, "PUBLIC");
        UUID unsaved = places.place("저장 해제");
        saved(4, unsaved);
        places.record(social.member(), unsaved).insert();
        almost("대조군", social.member(), "PUBLIC");

        assertThat(names(get(me, ""))).containsExactly("대조군");
    }

    @Test
    @DisplayName("폐업과 내가 저장한 곳은 빠지고, 휴업과 내가 방문이나 리뷰만 남긴 곳은 나온다. 시군구 코드는 필요 없다")
    void excludedPlaces() throws Exception {
        saved(5, places.place("폐업", "CLOSED"));
        UUID mine = places.place("내 저장");
        saved(5, mine);
        places.record(me, mine).saved(NOW, "star").insert();
        UUID mineHidden = places.place("내 비공개 저장");
        saved(5, mineHidden);
        places.record(me, mineHidden).saved(NOW, "star").visibility("PRIVATE").insert();
        saved(5, places.place("휴업", "TEMPORARILY_CLOSED"));
        UUID visited = places.place("방문만");
        saved(5, visited);
        places.record(me, visited).insert();
        jdbc.update("UPDATE profile_places SET status = 'VISITED' WHERE profile_id = ? AND place_id = ?", me, visited);
        UUID reviewed = places.place("리뷰만");
        saved(5, reviewed);
        places.record(me, reviewed).review(UUID.randomUUID(), 1, null, "좋아요", List.of()).insert();

        assertThat(names(get(me, ""))).containsExactlyInAnyOrder("휴업", "방문만", "리뷰만");
    }

    @Test
    @DisplayName("정렬은 공개 저장 수를 따른다. 카드의 savedProfileCount는 볼 수 있는 비공개 저장도 세어 더 클 수 있다")
    void orderIgnoresCardCount() throws Exception {
        UUID fewer = places.place("카드 수가 많음");
        saved(5, fewer);
        for (int i = 0; i < 2; i++) {
            UUID friend = social.privateMember();
            social.follow(me, friend, false);
            save(friend, fewer, NOW, "PUBLIC");
        }
        saved(6, places.place("공개 저장이 많음"));

        JsonNode body = get(me, "");

        assertThat(names(body)).containsExactly("공개 저장이 많음", "카드 수가 많음");
        assertThat(body.get("items").valueStream().map(item -> item.get("viewer").get("savedProfileCount").asLong()))
                .containsExactly(6L, 7L);
    }

    @Test
    @DisplayName("limit 2로 끝까지 넘기면 저장 수가 같은 장소가 페이지 경계에 걸려도 중복과 누락이 없다")
    void pagesThrough() throws Exception {
        UUID top = places.place("일곱");
        saved(7, top);
        List<UUID> ties = Stream.of("가", "나", "다").map(places::place).toList();
        ties.forEach(place -> saved(6, place));
        UUID last = places.place("다섯");
        saved(5, last);

        List<String> seen = social.allItems(me, PATH, 2).stream().map(item -> item.get("id").asString()).toList();

        assertThat(seen).containsExactlyElementsOf(Stream.of(Stream.of(top), ties.stream().sorted(byIdDescending()), Stream.of(last))
                .flatMap(part -> part).map(UUID::toString).toList());
    }

    @Test
    @DisplayName("비회원은 후보가 있어도 200 빈 목록이고 nextCursor는 null이다")
    void anonymousGetsEmpty() throws Exception {
        saved(5, places.place("후보"));
        assertThat(names(get(me, ""))).containsExactly("후보");

        HttpResponse<String> res = social.send("GET", PATH, null, null);

        assertThat(res.statusCode()).isEqualTo(200);
        social.assertNoStore(res);
        assertThat(social.body(res).get("items").isArray()).isTrue();
        assertThat(social.body(res).get("items").size()).isZero();
        assertThat(social.body(res).get("nextCursor").isNull()).isTrue();
    }

    @Test
    @DisplayName("토큰이 깨졌으면 401이 먼저고, limit, cursor 순서로 검사한다. 비회원도 같다")
    void errors() throws Exception {
        for (String authorization : new String[] {null, social.bearer(me)}) {
            for (String query : List.of("limit=0", "limit=101", "limit=abc", "limit=", "limit=0&cursor=!!!", "limit=1&limit=1",
                    "cursor=a&cursor=a")) {
                social.assertError(social.send("GET", PATH + "?" + query, authorization, null), 400, "VALIDATION_FAILED");
            }
            social.assertError(social.send("GET", PATH + "?cursor=!!!", authorization, null), 400, "INVALID_CURSOR");
        }
        social.assertError(social.send("GET", PATH + "?limit=0&cursor=!!!", "Bearer broken", null), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    @DisplayName("다른 프로필이나 다른 경로에 발급된 커서와 잘못된 정렬 키는 400 INVALID_CURSOR")
    void rejectsForeignCursor() throws Exception {
        saved(5, places.place("첫째"));
        saved(5, places.place("둘째"));
        String cursor = get(me, "?limit=1").get("nextCursor").asString();
        String key = "{\"saves\":5,\"id\":\"" + new UUID(0, 1) + "\"}";

        assertThat(get(me, "?cursor=" + cursor).get("items").size()).isEqualTo(1);
        assertThat(get(me, "?cursor=" + envelope(ROUTE, me, key)).get("items").size()).isZero();
        assertInvalidCursor(social.bearer(social.member()), cursor);
        assertInvalidCursor(null, cursor);
        assertInvalidCursor(social.bearer(me), envelope("GET /discovery/profiles", me, key));
        for (String bad : List.of("{\"saves\":0,\"id\":\"" + new UUID(0, 1) + "\"}", "{\"saves\":5,\"id\":null}", "{\"saves\":5}")) {
            assertInvalidCursor(social.bearer(me), envelope(ROUTE, me, bad));
        }
    }

    private void assertInvalidCursor(String authorization, String cursor) throws Exception {
        social.assertError(social.send("GET", PATH + "?cursor=" + cursor, authorization, null), 400, "INVALID_CURSOR");
    }

    private static String envelope(String route, UUID viewer, String key) {
        String json = "{\"v\":1,\"r\":\"" + route + "\",\"c\":{},\"p\":\"" + viewer + "\",\"k\":" + key + "}";
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    /** PostgreSQL uuid 내림차순. UUID.compareTo는 부호 있는 비교라 문자열로 비교한다. */
    private static Comparator<UUID> byIdDescending() {
        return Comparator.comparing(UUID::toString).reversed();
    }

    private void save(UUID profile, UUID place, Instant at, String visibility) {
        places.record(profile, place).saved(at, "star").visibility(visibility).insert();
    }

    private void saved(int profiles, UUID place) {
        saved(profiles, place, NOW);
    }

    private void saved(int profiles, UUID place, Instant at) {
        for (int i = 0; i < profiles; i++) {
            save(social.member(), place, at, "PUBLIC");
        }
    }

    private void almost(String name, UUID fifth, String visibility) {
        UUID place = places.place(name);
        saved(4, place);
        save(fifth, place, NOW, visibility);
    }

    /** @param query "?"로 시작하는 쿼리 또는 빈 문자열 */
    private JsonNode get(UUID viewer, String query) throws Exception {
        HttpResponse<String> res = social.send("GET", PATH + query, social.bearer(viewer), null);
        assertThat(res.statusCode()).isEqualTo(200);
        return social.body(res);
    }

    private static List<String> names(JsonNode body) {
        return body.get("items").valueStream().map(item -> item.get("name").asString()).toList();
    }

    private static List<UUID> ids(JsonNode body) {
        return body.get("items").valueStream().map(item -> UUID.fromString(item.get("id").asString())).toList();
    }
}
