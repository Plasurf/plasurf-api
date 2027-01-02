package com.plasurf.api.feed.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
 * 지인 리뷰 피드를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/feed-and-posts.md "지인 리뷰 피드 조회", design/api/places-and-records.md "장소의 대표 리뷰 목록 조회",
 *       openapi member/posts-and-feeds.yaml listFollowingReviewFeed, FollowingReviewPage, policies/product-policy.md "콘텐츠와 프로필의 공개 범위"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("지인 리뷰 피드 API")
class FollowingReviewFeedControllerTest {

    private static final String FEED = "/feed/following-reviews";
    private static final Instant T = NOW.minus(Duration.ofHours(1));

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private SocialFixture f;
    private PlaceFixture p;
    private UUID me;
    private UUID place;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        p = new PlaceFixture(jdbc);
        p.clear(f);
        me = f.member();
        place = p.place("장소");
    }

    @AfterEach
    void tearDown() {
        p.clear(f);
    }

    private HttpResponse<String> get(UUID viewer, String path) throws Exception {
        return f.send("GET", path, f.bearer(viewer), null);
    }

    private JsonNode ok(UUID viewer, String path) throws Exception {
        HttpResponse<String> res = get(viewer, path);
        assertThat(res.statusCode()).as(path).isEqualTo(200);
        f.assertNoStore(res);
        return f.body(res);
    }

    /** 같은 시각 항목의 순서를 우연에 맡기지 않도록 크기를 정한 ID */
    private static UUID id(int n) {
        return new UUID(0x0190_0000_0000_7000L, 0x8000_0000_0000_0000L + n);
    }

    private UUID followed() {
        UUID other = f.member();
        f.follow(me, other, false);
        return other;
    }

    private UUID review(UUID id, UUID author, UUID reviewPlace, String visibility, Instant updatedAt) {
        p.record(author, reviewPlace).visibility(visibility).review(id, 2, new BigDecimal("4.5"), "본문", List.of()).insert();
        jdbc.update("UPDATE profile_places SET review_updated_at = ? WHERE review_id = ?", SocialFixture.ts(updatedAt), id);
        return id;
    }

    private static List<String> reviewIds(Iterable<JsonNode> items) {
        List<String> ids = new ArrayList<>();
        items.forEach(item -> ids.add(item.get("review").get("id").asString()));
        return ids;
    }

    @Test
    @DisplayName("항목은 { place, review }이고 리뷰마다 자기 장소의 요약을 붙인다. 최근에 바뀐 리뷰가 먼저다")
    void shapeAndOrder() throws Exception {
        UUID author = followed();
        UUID otherPlace = p.place("다른 곳", "CLOSED");
        review(id(2), author, place, "PUBLIC", T.minusSeconds(60));
        review(id(1), author, otherPlace, "PUBLIC", T);

        JsonNode page = ok(me, FEED);

        assertThat(page.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
        assertThat(page.get("nextCursor").isNull()).isTrue();
        assertThat(reviewIds(page.get("items"))).containsExactly(id(1).toString(), id(2).toString());
        JsonNode item = page.get("items").get(0);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("place", "review");
        assertThat(item.get("place").get("id").asString()).isEqualTo(otherPlace.toString());
        assertThat(item.get("place").get("businessStatus").asString()).isEqualTo("closed");
        assertThat(item.get("place").get("viewer").get("savedProfileCount").asInt()).isZero();
        assertThat(item.get("review").propertyNames()).containsExactlyInAnyOrder("id", "rating", "text", "photos", "createdAt", "updatedAt",
                "version", "author", "placeId");
        assertThat(item.get("review").get("placeId").asString()).isEqualTo(otherPlace.toString());
        assertThat(item.get("review").get("author").get("id").asString()).isEqualTo(author.toString());
        assertThat(item.get("review").get("updatedAt").asString()).isEqualTo(T.toString());
        assertThat(page.get("items").get(1).get("place").get("id").asString()).isEqualTo(place.toString());
    }

    @Test
    @DisplayName("팔로우하고 읽을 수 있는 리뷰만 준다. 장소 대표 리뷰 목록의 scope=following은 그중 그 장소의 리뷰만이다")
    void sameConditionAsPlaceList() throws Exception {
        UUID privateAuthor = f.privateMember();
        f.follow(me, privateAuthor, false);
        review(id(1), privateAuthor, place, "PUBLIC", T);
        UUID designatedMe = followed();
        f.follow(designatedMe, me, true);
        review(id(2), designatedMe, place, "CLOSE_FRIENDS", T);
        review(id(3), designatedMe, p.place("다른 곳"), "PUBLIC", T);
        review(id(10), followed(), place, "CLOSE_FRIENDS", T);
        review(id(11), followed(), place, "PRIVATE", T);
        review(id(12), f.member(), place, "PUBLIC", T);
        review(id(13), me, place, "PUBLIC", T);
        UUID author = followed();
        p.restrictReview(review(id(14), author, place, "PUBLIC", T), author);
        UUID restrictedAuthor = followed();
        review(id(15), restrictedAuthor, place, "PUBLIC", T);
        f.restrict(restrictedAuthor, null);
        UUID blocker = followed();
        review(id(16), blocker, place, "PUBLIC", T);
        f.block(blocker, me);
        UUID deleted = followed();
        review(id(17), deleted, place, "PUBLIC", T);
        f.deleteProfile(deleted);
        p.record(followed(), place).saved(T, null).memo("리뷰 없음").insert();

        List<String> feed = reviewIds(ok(me, FEED).get("items"));

        assertThat(feed).containsExactly(id(3).toString(), id(2).toString(), id(1).toString());
        List<String> placeList = ok(me, "/places/" + place + "/representative-reviews?scope=following").get("items").valueStream()
                .map(item -> item.get("id").asString()).toList();
        assertThat(placeList).containsExactly(id(2).toString(), id(1).toString());
    }

    @Test
    @DisplayName("커서로 이어 받으면 장소가 달라도 같은 변경 시각이 페이지 경계에 걸쳐 빠지거나 겹치지 않는다")
    void pages() throws Exception {
        UUID author = followed();
        review(id(9), author, place, "PUBLIC", T.minusSeconds(1));
        for (int i = 1; i <= 3; i++) {
            review(id(i), author, p.place("장소" + i), "PUBLIC", T);
        }

        assertThat(reviewIds(f.allItems(me, FEED, 2))).containsExactly(id(3).toString(), id(2).toString(), id(1).toString(), id(9).toString());
    }

    @Test
    @DisplayName("장소 목록이나 다른 프로필에 발급된 커서는 400 INVALID_CURSOR다")
    void cursorScope() throws Exception {
        review(id(1), followed(), place, "PUBLIC", T);
        review(id(2), followed(), place, "PUBLIC", T);
        String mine = ok(me, FEED + "?limit=1").get("nextCursor").asString();
        String placeCursor = ok(me, "/places/" + place + "/representative-reviews?scope=following&limit=1").get("nextCursor").asString();

        assertThat(reviewIds(ok(me, FEED + "?cursor=" + mine).get("items"))).containsExactly(id(1).toString());
        f.assertError(get(f.member(), FEED + "?cursor=" + mine), 400, "INVALID_CURSOR");
        f.assertError(get(me, FEED + "?cursor=" + placeCursor), 400, "INVALID_CURSOR");
    }

    @Test
    @DisplayName("지인 리뷰가 없으면 빈 목록이고, 오류는 401 → limit → cursor 순서다. 같은 쿼리를 여러 번 보내면 400이다")
    void emptyAndErrors() throws Exception {
        assertThat(ok(me, FEED).get("items").size()).isZero();
        f.assertError(f.send("GET", FEED + "?limit=0", null, null), 401, "AUTHENTICATION_REQUIRED");
        for (String query : List.of("limit=0&cursor=bad", "limit=", "limit=1&limit=1", "cursor=a&cursor=a")) {
            f.assertError(get(me, FEED + "?" + query), 400, "VALIDATION_FAILED");
        }
        f.assertError(get(me, FEED + "?cursor=bad"), 400, "INVALID_CURSOR");
        f.assertError(get(me, FEED + "?cursor="), 400, "INVALID_CURSOR");
    }
}
