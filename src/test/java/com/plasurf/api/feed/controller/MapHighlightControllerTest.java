package com.plasurf.api.feed.controller;

import static com.plasurf.api.social.controller.SocialFixture.ts;
import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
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
 * 지도 하이라이트 조회 API를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/feed-and-posts.md "지도 하이라이트 조회", "피드 정렬과 하이라이트",
 *       policies/product-policy.md "NEW·OPEN·HOT과 추천", design/api/openapi/member/posts-and-feeds.yaml listMapHighlights
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("지도 하이라이트 조회 API")
class MapHighlightControllerTest {

    private static final String AREA = "south=37&west=126&north=38&east=128";
    private static final Instant WEEK_AGO = NOW.minus(Duration.ofHours(168));
    private static final Instant TOO_OLD = WEEK_AGO.minusNanos(1000);
    private static final LocalDate TODAY = LocalDate.parse("2026-12-11");

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    FixedTestClock.Adjustable clock;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private SocialFixture social;
    private PlaceFixture places;

    @BeforeEach
    void setUp() {
        social = new SocialFixture(port, jdbc, issuer);
        places = new PlaceFixture(jdbc);
        places.clear(social);
    }

    @AfterEach
    void tearDown() {
        clock.reset();
        places.clear(social);
    }

    /** 한국 시간 2026-12-11 01:00은 UTC로 2026-12-10이다. UTC 날짜로 판정하면 오늘 개업한 장소가 빠진다. */
    @Test
    @DisplayName("비회원은 open만 받는다. 한국 날짜로 30일 전부터 오늘까지이고 최근 개업, 같으면 ID 내림차순이다")
    void openForAnonymous() throws Exception {
        clock.set(Instant.parse("2026-12-10T16:00:00Z"));
        opened("오늘", TODAY);
        opened("30일 전", TODAY.minusDays(30));
        opened("31일 전", TODAY.minusDays(31));
        opened("내일", TODAY.plusDays(1));
        UUID first = opened("같은 날", TODAY.minusDays(1));
        UUID second = opened("같은 날", TODAY.minusDays(1));
        owner.update("UPDATE places SET business_status = 'CLOSED', business_status_source = '테스트', business_status_verified_at = ? "
                + "WHERE id = ?", ts(NOW), opened("폐업", TODAY));
        places.moveTo(opened("경계 밖", TODAY), 39, 127);
        saved(5, region("저장 많음"), NOW.minus(Duration.ofDays(1)));

        HttpResponse<String> res = social.send("GET", "/discovery/map-highlights?" + AREA, null, null);
        JsonNode body = social.body(res);

        social.assertNoStore(res);
        assertThat(names(body, "open")).containsExactly("오늘", "같은 날", "같은 날", "30일 전");
        assertThat(body.get("items").size()).isEqualTo(4);
        assertThat(body.get("items").valueStream().map(item -> item.get("place").get("id").asString()).skip(1).limit(2))
                .containsExactlyElementsOf(List.of(first, second).stream().map(UUID::toString).sorted().toList().reversed());
        JsonNode item = body.get("items").get(0);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("kind", "place", "openedOn");
        assertThat(item.get("openedOn").asString()).isEqualTo("2026-12-11");
        assertThat(item.get("place").get("viewer").isNull()).isTrue();
        assertThat(body.get("truncated").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("new는 팔로우한 프로필의 볼 수 있는 최근 168시간 첫 리뷰이고 장소마다 가장 최근 것 하나다")
    void newReviews() throws Exception {
        UUID me = social.member();
        UUID friend = followed(me, social.member());
        UUID other = followed(me, social.member());
        UUID shared = places.place("두 리뷰");
        reviewed(friend, shared, NOW.minus(Duration.ofHours(3)), "PUBLIC");
        UUID latest = reviewed(other, shared, NOW.minus(Duration.ofHours(2)), "PUBLIC");
        // 더 최근이지만 볼 수 없는 리뷰. 장소마다 하나를 먼저 고른 뒤 열람을 확인하면 이 장소가 통째로 빠진다.
        reviewed(followed(me, social.member()), shared, NOW.minus(Duration.ofHours(1)), "PRIVATE");
        reviewed(friend, places.place("경계"), WEEK_AGO, "PUBLIC");
        reviewed(friend, places.place("기간 밖"), TOO_OLD, "PUBLIC");
        reviewed(friend, places.place("미래"), NOW.plusSeconds(1), "PUBLIC");
        UUID closeFriend = followed(me, social.privateMember());
        social.follow(closeFriend, me, true);
        reviewed(closeFriend, places.place("친한 친구"), NOW.minus(Duration.ofHours(1)), "CLOSE_FRIENDS");
        reviewed(friend, places.place("친한 친구 아님"), NOW, "CLOSE_FRIENDS");
        reviewed(friend, places.place("나만 보기"), NOW, "PRIVATE");
        places.restrictReview(reviewed(friend, places.place("리뷰 제한"), NOW, "PUBLIC"), friend);
        UUID blocker = followed(me, social.member());
        social.block(blocker, me);
        reviewed(blocker, places.place("차단"), NOW, "PUBLIC");
        reviewed(social.member(), places.place("팔로우 안 함"), NOW, "PUBLIC");
        reviewed(me, places.place("내 리뷰"), NOW, "PUBLIC");
        reviewed(friend, places.place("폐업", "CLOSED"), NOW, "PUBLIC");
        reviewed(friend, places.moveTo(places.place("경계 밖"), 39, 127), NOW, "PUBLIC");

        JsonNode body = get(me);

        assertThat(names(body, "new")).containsExactly("친한 친구", "두 리뷰", "경계");
        assertThat(body.get("items").size()).isEqualTo(3);
        JsonNode item = body.get("items").get(1);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("kind", "place", "reviewId", "reviewCreatedAt");
        assertThat(item.get("reviewId").asString()).isEqualTo(latest.toString());
        assertThat(Instant.parse(item.get("reviewCreatedAt").asString())).isEqualTo(NOW.minus(Duration.ofHours(2)));
    }

    @Test
    @DisplayName("new의 작성 시각이 같으면 장소 안에서도, 장소 사이에서도 리뷰 ID 내림차순이다")
    void newTie() throws Exception {
        UUID me = social.member();
        UUID shared = places.place("같은 장소");
        for (int i = 1; i <= 2; i++) {
            reviewed(followed(me, social.member()), shared, NOW, "PUBLIC", new UUID(0, i * 2));
        }
        reviewed(followed(me, social.member()), places.place("큰 ID"), NOW, "PUBLIC", new UUID(0, 5));
        reviewed(followed(me, social.member()), places.place("작은 ID"), NOW, "PUBLIC", new UUID(0, 1));

        JsonNode body = get(me);

        assertThat(names(body, "new")).containsExactly("큰 ID", "같은 장소", "작은 ID");
        assertThat(body.get("items").get(1).get("reviewId").asString()).isEqualTo(new UUID(0, 4).toString());
    }

    @Test
    @DisplayName("hot은 볼 수 있는 저장이 5개 이상인 시군구 확인 장소다. 4개, 폐업, 경계 밖은 넣지 않는다")
    void hotThreshold() throws Exception {
        UUID me = social.member();
        saved(4, region("넷"), NOW);
        saved(5, region("다섯"), WEEK_AGO);
        saved(6, region("여섯"), NOW);
        saved(5, places.place("시군구 없음"), NOW);
        UUID old = region("기간 밖");
        saved(4, old, NOW);
        saved(1, old, TOO_OLD);
        saved(1, old, NOW.plusSeconds(1));
        UUID mine = region("내 저장 포함");
        saved(4, mine, NOW);
        save(me, mine, NOW, "PUBLIC");
        UUID closed = region("폐업");
        saved(5, closed, NOW);
        owner.update("UPDATE places SET business_status = 'CLOSED', business_status_source = '테스트', business_status_verified_at = ? "
                + "WHERE id = ?", ts(NOW), closed);
        saved(5, places.moveTo(region("경계 밖"), 39, 127), NOW);

        JsonNode body = get(me);

        assertThat(names(body, "hot")).first().isEqualTo("여섯");
        assertThat(names(body, "hot")).containsExactlyInAnyOrder("여섯", "다섯", "내 저장 포함");
        JsonNode item = body.get("items").get(0);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("kind", "place", "weeklySaves");
        assertThat(item.get("weeklySaves").asLong()).isEqualTo(6);
    }

    /** 장소마다 셀 수 있는 저장 4개에 세면 안 되는 저장 하나를 더한다. 조건이 하나라도 빠지면 그 장소가 나온다. */
    @Test
    @DisplayName("hot은 현재 공개 프로필의 전체 공개 저장만 세고 열람자가 볼 수 없는 저장은 뺀다")
    void hotExcludes() throws Exception {
        UUID me = social.member();
        UUID privateFriend = followed(me, social.privateMember());
        UUID closeFriend = followed(me, social.member());
        social.follow(closeFriend, me, true);
        UUID restricted = social.member();
        social.restrict(restricted, null);
        UUID blocker = social.member();
        social.block(blocker, me);
        UUID blocked = social.member();
        social.block(me, blocked);
        almostHot("비공개 프로필", privateFriend, "PUBLIC");
        almostHot("친한 친구 공개", closeFriend, "CLOSE_FRIENDS");
        almostHot("나만 보기", social.member(), "PRIVATE");
        almostHot("탈퇴 예약", social.profile(social.account("WITHDRAWAL_PENDING"), "PUBLIC"), "PUBLIC");
        almostHot("노출 제한", restricted, "PUBLIC");
        almostHot("나를 차단", blocker, "PUBLIC");
        almostHot("내가 차단", blocked, "PUBLIC");

        assertThat(get(me).get("items").size()).isZero();
    }

    @Test
    @DisplayName("new, open, hot 순서로 잇고 한 장소가 여러 종류에 나온다. hot의 저장 수가 같으면 ID 내림차순이다")
    void kindsInOrder() throws Exception {
        UUID me = social.member();
        UUID all = region("모두");
        owner.update("UPDATE places SET opened_on = ?, opening_source = '테스트' WHERE id = ?", TODAY, all);
        saved(5, all, NOW);
        reviewed(followed(me, social.member()), all, NOW, "PUBLIC");
        UUID second = region("둘째");
        saved(5, second, NOW);

        JsonNode body = get(me);

        assertThat(body.get("items").valueStream().map(item -> item.get("kind").asString()))
                .containsExactly("new", "open", "hot", "hot");
        assertThat(body.get("items").valueStream().skip(2).map(item -> item.get("place").get("id").asString()))
                .containsExactlyElementsOf(List.of(all, second).stream().map(UUID::toString).sorted().toList().reversed());
        assertThat(body.get("items").get(0).get("place").get("viewer").isNull()).isFalse();
    }

    @Test
    @DisplayName("종류별 20개까지이고 하나라도 넘으면 truncated다. 볼 수 없는 리뷰와 저장은 영향이 없다")
    void truncated() throws Exception {
        UUID me = social.member();
        UUID friend = followed(me, social.member());
        List<UUID> savers = IntStream.range(0, 5).mapToObj(i -> social.member()).toList();
        for (int i = 0; i < 20; i++) {
            UUID place = region("장소 " + i);
            owner.update("UPDATE places SET opened_on = ?, opening_source = '테스트' WHERE id = ?", TODAY, place);
            reviewed(friend, place, NOW, "PUBLIC");
            savers.forEach(saver -> save(saver, place, NOW, "PUBLIC"));
        }
        UUID hidden = region("안 보임");
        reviewed(friend, hidden, NOW, "PRIVATE");
        savers.subList(0, 4).forEach(saver -> save(saver, hidden, NOW, "PUBLIC"));
        save(social.member(), hidden, NOW, "PRIVATE");

        JsonNode body = get(me);
        assertThat(body.get("items").size()).isEqualTo(60);
        assertThat(body.get("truncated").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("new, open, hot 어느 하나만 21곳이어도 20개까지 주고 truncated다")
    void truncatedByEachKind() throws Exception {
        UUID me = social.member();
        UUID friend = followed(me, social.member());
        List<UUID> savers = IntStream.range(0, 5).mapToObj(i -> social.member()).toList();
        List<UUID> found = IntStream.range(0, 21).mapToObj(i -> region("장소 " + i)).toList();

        found.forEach(place -> reviewed(friend, place, NOW, "PUBLIC"));
        assertTruncated(me, "new");
        jdbc.update("DELETE FROM profile_places");
        found.forEach(place -> owner.update("UPDATE places SET opened_on = ?, opening_source = '테스트' WHERE id = ?", TODAY, place));
        assertTruncated(me, "open");
        owner.update("UPDATE places SET opened_on = NULL, opening_source = NULL");
        found.forEach(place -> savers.forEach(saver -> save(saver, place, NOW, "PUBLIC")));
        assertTruncated(me, "hot");
    }

    @Test
    @DisplayName("경계가 잘못되면 400이고, 토큰이 깨졌으면 401이 먼저다")
    void errors() throws Exception {
        String inverted = "/discovery/map-highlights?south=38&west=126&north=37&east=128";

        social.assertError(social.send("GET", inverted, null, null), 400, "VALIDATION_FAILED");
        social.assertError(social.send("GET", "/discovery/map-highlights?" + AREA + "&south=37", null, null), 400, "VALIDATION_FAILED");
        social.assertError(social.send("GET", "/discovery/map-highlights", null, null), 400, "VALIDATION_FAILED");
        social.assertError(social.send("GET", inverted, "Bearer broken", null), 401, "AUTHENTICATION_REQUIRED");
    }

    private void assertTruncated(UUID me, String kind) throws Exception {
        JsonNode body = get(me);
        assertThat(names(body, kind)).hasSize(20);
        assertThat(body.get("items").size()).isEqualTo(20);
        assertThat(body.get("truncated").asBoolean()).as(kind).isTrue();
    }

    private UUID followed(UUID me, UUID other) {
        social.follow(me, other, false);
        return other;
    }

    private UUID opened(String name, LocalDate date) {
        UUID place = places.place(name);
        owner.update("UPDATE places SET opened_on = ?, opening_source = '테스트' WHERE id = ?", date, place);
        return place;
    }

    private UUID region(String name) {
        UUID place = places.place(name);
        owner.update("UPDATE places SET sigungu_code = '11110' WHERE id = ?", place);
        return place;
    }

    private void save(UUID profile, UUID place, Instant at, String visibility) {
        places.record(profile, place).saved(at, "star").visibility(visibility).insert();
    }

    private void saved(int profiles, UUID place, Instant at) {
        for (int i = 0; i < profiles; i++) {
            save(social.member(), place, at, "PUBLIC");
        }
    }

    private void almostHot(String name, UUID fifth, String visibility) {
        UUID place = region(name);
        saved(4, place, NOW);
        save(fifth, place, NOW, visibility);
    }

    private UUID reviewed(UUID profile, UUID place, Instant createdAt, String visibility) {
        return reviewed(profile, place, createdAt, visibility, UUID.randomUUID());
    }

    /** 최초 작성 시각을 정하고 수정 시각은 지금으로 둔다(수정이 기간을 늘리지 않는지 함께 본다). */
    private UUID reviewed(UUID profile, UUID place, Instant createdAt, String visibility, UUID reviewId) {
        UUID record = places.record(profile, place).visibility(visibility).review(reviewId, 2, null, "좋아요", List.of()).insert();
        jdbc.update("UPDATE profile_places SET review_created_at = ?, review_updated_at = ? WHERE id = ?", ts(createdAt),
                ts(createdAt.isAfter(NOW) ? createdAt : NOW), record);
        return reviewId;
    }

    private JsonNode get(UUID viewer) throws Exception {
        HttpResponse<String> res = social.send("GET", "/discovery/map-highlights?" + AREA, social.bearer(viewer), null);
        assertThat(res.statusCode()).isEqualTo(200);
        return social.body(res);
    }

    private static List<String> names(JsonNode body, String kind) {
        return body.get("items").valueStream().filter(item -> item.get("kind").asString().equals(kind))
                .map(item -> item.get("place").get("name").asString()).toList();
    }
}
