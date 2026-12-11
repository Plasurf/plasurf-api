package com.plasurf.api.feed.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.support.PostgresTestDatabase;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 홈 피드 API를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/feed-and-posts.md "홈 피드 조회", "게시글 응답 형식", "피드 정렬과 하이라이트",
 *       design/api/places-and-records.md "장소 응답 형식", "장소 기록과 대표 리뷰 응답 형식", "파일 전송과 열람 순서",
 *       policies/product-policy.md "콘텐츠와 프로필의 공개 범위", "저장 수와 관계 수"(PR #13), "홈 피드",
 *       design/api/openapi/member/posts-and-feeds.yaml getHomeFeed, HomeFeedPage, FeedItem, Post,
 *       components.yaml PlaceSummary, PlaceViewer, RepresentativeReview, ReviewContent, MediaRef, ProfileRef, common.yaml PlacePublicFields
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, HomeFeedControllerTest.TestBeans.class})
// 끝나면 컨텍스트와 연결 풀을 닫는다. 남겨 두면 캐시된 컨텍스트의 풀이 쌓여 뒤에 도는 MyNotificationsControllerTest가
// "Failed to obtain JDBC Connection"으로 실패했다(2026-12-12 ./gradlew build, 17건).
@DirtiesContext
@DisplayName("홈 피드 API")
class HomeFeedControllerTest {

    static final Instant NOW = Instant.parse("2026-12-12T03:00:00Z");
    private static final String FEED = "/api/v1/feed/home";
    /** src/test/resources/config/application.yml plasurf.place-photo-base-url */
    private static final String PHOTO_BASE = "https://photos.test.invalid/media/";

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
    private UUID category;
    private UUID place;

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
        me = insertProfile(meAccount, true, "PUBLIC");
        category = insertCategory("cafe", "카페", "coffee");
        place = insertPlace("기본 장소", "OPERATING");
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("팔로우한 프로필의 콘텐츠가 없으면 items는 빈 배열, nextCursor는 null이고 캐시 금지 헤더가 붙는다")
    void emptyFeed() throws Exception {
        UUID stranger = activeProfile("PUBLIC");
        insertPost(stranger, place, NOW);

        HttpResponse<String> res = get(bearer(me), "");

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        JsonNode body = json.readTree(res.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
        assertThat(body.get("items").isArray()).isTrue();
        assertThat(body.get("items").size()).isZero();
        assertThat(body.get("nextCursor").isNull()).isTrue();
    }

    /**
     * 같은 시각의 항목은 고정 UUID를 작은 것부터 넣어 정렬 없이 우연히 맞지 않게 한다.
     * 리뷰는 최초 작성 시각이 아니라 마지막 내용 변경 시각, 게시글은 수정 시각이 아니라 작성 시각으로 놓인다.
     */
    @Test
    @DisplayName("게시글 작성 시각과 리뷰 마지막 변경 시각의 내림차순, 같으면 게시글 우선, 같은 종류에서는 id 내림차순이다")
    void ordersByActivityThenPostFirstThenId() throws Exception {
        UUID author = followed("PUBLIC");
        UUID other = followed("PUBLIC");
        UUID reviewLow = insertReview(id(1), author, insertPlace("A", "OPERATING"), "PUBLIC", NOW.minus(Duration.ofDays(9)), NOW.minusSeconds(60));
        UUID reviewHigh = insertReview(id(2), other, insertPlace("B", "OPERATING"), "PUBLIC", NOW.minusSeconds(60), NOW.minusSeconds(60));
        UUID postLow = insertPost(id(3), author, place, NOW.minusSeconds(60), NOW);
        UUID postHigh = insertPost(id(4), other, place, NOW.minusSeconds(60), NOW.minusSeconds(60));
        UUID newestReview = insertReview(id(5), author, insertPlace("C", "OPERATING"), "PUBLIC", NOW.minus(Duration.ofDays(30)), NOW);
        UUID oldestPost = insertPost(id(6), other, place, NOW.minus(Duration.ofDays(1)), NOW);

        JsonNode items = json.readTree(get(bearer(me), "").body()).get("items");

        assertThat(entries(items)).containsExactly("review:" + newestReview, "post:" + postHigh, "post:" + postLow,
                "review:" + reviewHigh, "review:" + reviewLow, "post:" + oldestPost);
    }

    @Test
    @DisplayName("limit 2로 끝까지 넘기면 같은 시각에 두 종류가 섞여 있어도 중복과 누락 없이 정렬 순서대로 모두 나오고, 마지막 nextCursor는 null이다")
    void pagesThroughWithoutGapsOrDuplicates() throws Exception {
        UUID author = followed("PUBLIC");
        List<String> expected = List.of(
                "post:" + insertPost(id(9), author, place, NOW, NOW),
                "post:" + insertPost(id(5), author, place, NOW, NOW),
                "review:" + insertReview(id(8), author, insertPlace("A", "OPERATING"), "PUBLIC", NOW, NOW),
                "review:" + insertReview(id(3), author, insertPlace("B", "OPERATING"), "PUBLIC", NOW, NOW),
                "review:" + insertReview(id(7), author, insertPlace("C", "OPERATING"), "PUBLIC", NOW, NOW.minusSeconds(60)),
                "post:" + insertPost(id(1), author, place, NOW.minusSeconds(120), NOW));

        List<String> seen = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        String cursor = null;
        do {
            JsonNode body = json.readTree(get(bearer(me), "limit=2" + (cursor == null ? "" : "&cursor=" + cursor)).body());
            sizes.add(body.get("items").size());
            seen.addAll(entries(body.get("items")));
            cursor = body.get("nextCursor").isNull() ? null : body.get("nextCursor").asString();
        } while (cursor != null && sizes.size() < 10);

        assertThat(sizes).containsExactly(2, 2, 2);
        assertThat(seen).containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("limit은 기본 20이고 정확히 limit건이면 nextCursor는 null이다")
    void limitDefaultAndExact() throws Exception {
        UUID author = followed("PUBLIC");
        for (int i = 0; i < 21; i++) {
            insertPost(author, place, NOW.minusSeconds(i));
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
        @DisplayName("다른 프로필에 발급된 커서는 같은 계정의 프로필이어도, 다른 목록의 커서도 400 INVALID_CURSOR")
        void rejectsCursorOfAnotherProfileOrList() throws Exception {
            UUID author = followed("PUBLIC");
            insertPost(author, place, NOW);
            insertPost(author, place, NOW.minusSeconds(1));
            UUID sibling = insertProfile(meAccount, false, "PUBLIC");
            String cursor = json.readTree(get(bearer(me), "limit=1").body()).get("nextCursor").asString();
            String notificationCursor = envelope("GET /me/notifications", "{\"createdAt\":\"" + NOW + "\",\"id\":\"" + id(1) + "\"}");

            HttpResponse<String> mine = get(bearer(me), "limit=1&cursor=" + cursor);

            assertThat(mine.statusCode()).isEqualTo(200);
            assertError(get(bearer(sibling), "limit=1&cursor=" + cursor), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "cursor=" + notificationCursor), 400, "INVALID_CURSOR");
        }

        /** 앞선 커서 PR 교훈: 정한 문자열만 받는다. 대소문자, 다른 이름, 숫자, 빈 값, 빠진 필드는 모두 형식 오류다. */
        @Test
        @DisplayName("정렬 키의 kind가 post, review가 아니거나 빠지면 400 INVALID_CURSOR. post, review는 받는다")
        void acceptsOnlyKnownKinds() throws Exception {
            for (String kind : List.of("\"POST\"", "\"Review\"", "\"note\"", "\"\"", "1", "0", "true", "null")) {
                assertError(get(bearer(me), "cursor=" + feedCursor(NOW.toString(), kind)), 400, "INVALID_CURSOR");
            }
            String missingKind = envelope(HOME, "{\"activityAt\":\"" + NOW + "\",\"id\":\"" + id(1) + "\"}");
            assertError(get(bearer(me), "cursor=" + missingKind), 400, "INVALID_CURSOR");

            assertThat(get(bearer(me), "cursor=" + feedCursor(NOW.toString(), "\"post\"")).statusCode()).isEqualTo(200);
            assertThat(get(bearer(me), "cursor=" + feedCursor(NOW.toString(), "\"review\"")).statusCode()).isEqualTo(200);
        }

        @Test
        @DisplayName("정렬 키의 시각이 저장할 수 없는 범위면 400 INVALID_CURSOR, 양 끝은 받는다")
        void timeRange() throws Exception {
            for (String at : List.of("+300000-01-01T00:00:00Z", "+10000-01-01T00:00:00Z", "0000-12-31T23:59:59.999999Z")) {
                assertError(get(bearer(me), "cursor=" + feedCursor(at, "\"post\"")), 400, "INVALID_CURSOR");
            }

            assertThat(get(bearer(me), "cursor=" + feedCursor("9999-12-31T23:59:59.999999Z", "\"review\"")).statusCode()).isEqualTo(200);
            assertThat(get(bearer(me), "cursor=" + feedCursor("0001-01-01T00:00:00Z", "\"post\"")).statusCode()).isEqualTo(200);
        }

        /** 리뷰 키 뒤에는 같은 시각의 게시글이 오지 않는다(게시글이 먼저다). 같은 시각의 더 작은 id 리뷰와 더 오래된 항목만 온다. */
        @Test
        @DisplayName("리뷰 키로 이어 읽으면 같은 시각의 게시글은 이미 지나갔고, 같은 시각의 더 작은 id 리뷰부터 나온다")
        void reviewKeyContinuesAfterPostsOfSameTime() throws Exception {
            UUID author = followed("PUBLIC");
            insertPost(id(9), author, place, NOW, NOW);
            UUID smaller = insertReview(id(2), author, insertPlace("A", "OPERATING"), "PUBLIC", NOW, NOW);
            insertReview(id(5), author, insertPlace("B", "OPERATING"), "PUBLIC", NOW, NOW);
            UUID older = insertPost(id(1), author, place, NOW.minusSeconds(1), NOW);

            String after = "{\"activityAt\":\"" + NOW + "\",\"kind\":\"review\",\"id\":\"" + id(5) + "\"}";
            JsonNode items = json.readTree(get(bearer(me), "cursor=" + envelope(HOME, after)).body()).get("items");

            assertThat(entries(items)).containsExactly("review:" + smaller, "post:" + older);
        }
    }

    @Test
    @DisplayName("게시글 항목은 { kind: post, post }이고 Post는 문서의 여덟 필드다. restricted는 없고 사진은 순서대로 게시글 사진 경로다")
    void postItemShape() throws Exception {
        UUID author = followed("PUBLIC");
        UUID authorPhoto = insertMedia(author);
        jdbc.update("UPDATE profiles SET nickname = '작성자', photo_media_id = ? WHERE id = ?", authorPhoto, author);
        UUID post = insertPost(author, place, NOW.minus(Duration.ofHours(2)));
        jdbc.update("UPDATE posts SET body = '본문', content_version = 3, updated_at = ? WHERE id = ?", ts(NOW), post);
        UUID second = insertMedia(author);
        UUID first = insertMedia(author);
        jdbc.update("INSERT INTO post_photos (post_id, media_id, position) VALUES (?, ?, 2), (?, ?, 1)", post, second, post, first);

        JsonNode item = json.readTree(get(bearer(me), "").body()).get("items").get(0);

        assertThat(item.propertyNames()).containsExactlyInAnyOrder("kind", "post");
        assertThat(item.get("kind").asString()).isEqualTo("post");
        JsonNode body = item.get("post");
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("id", "place", "author", "text", "photos", "createdAt", "updatedAt", "version");
        assertThat(body.get("id").asString()).isEqualTo(post.toString());
        assertThat(body.get("place").get("id").asString()).isEqualTo(place.toString());
        assertThat(body.get("text").asString()).isEqualTo("본문");
        assertThat(body.get("version").isString()).isTrue();
        assertThat(body.get("version").asString()).isEqualTo("3");
        assertThat(Instant.parse(body.get("createdAt").asString())).isEqualTo(NOW.minus(Duration.ofHours(2)));
        assertThat(Instant.parse(body.get("updatedAt").asString())).isEqualTo(NOW);
        assertThat(body.get("photos").size()).isEqualTo(2);
        assertThat(body.get("photos").get(0).propertyNames()).containsExactlyInAnyOrder("id", "accessPath");
        assertThat(body.get("photos").get(0).get("id").asString()).isEqualTo(first.toString());
        assertThat(body.get("photos").get(0).get("accessPath").asString()).isEqualTo("/posts/" + post + "/photos/" + first);
        assertThat(body.get("photos").get(1).get("id").asString()).isEqualTo(second.toString());
        JsonNode ref = body.get("author");
        assertThat(ref.propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo");
        assertThat(ref.get("id").asString()).isEqualTo(author.toString());
        assertThat(ref.get("username").asString()).isEqualTo(username(author));
        assertThat(ref.get("nickname").asString()).isEqualTo("작성자");
        assertThat(ref.get("photo").get("accessPath").asString()).isEqualTo("/profiles/" + author + "/photo/" + authorPhoto);
    }

    @Test
    @DisplayName("본문 없는 게시글의 text, 닉네임과 사진 없는 작성자의 nickname, photo는 null이고 사진 없는 글의 photos는 빈 배열이다")
    void postNullFields() throws Exception {
        UUID author = followed("PUBLIC");
        insertPost(author, place, NOW);

        JsonNode post = json.readTree(get(bearer(me), "").body()).get("items").get(0).get("post");

        assertThat(post.get("text").isNull()).isTrue();
        assertThat(post.get("photos").size()).isZero();
        assertThat(post.get("author").get("nickname").isNull()).isTrue();
        assertThat(post.get("author").get("photo").isNull()).isTrue();
    }

    @Test
    @DisplayName("리뷰 항목은 { kind: review, place, review }이고 리뷰는 ReviewContent와 author, placeId다. 메모와 공개 범위는 없다")
    void reviewItemShape() throws Exception {
        UUID author = followed("PUBLIC");
        UUID reviewPlace = insertPlace("리뷰 장소", "OPERATING");
        UUID review = insertReview(UUID.randomUUID(), author, reviewPlace, "PUBLIC", NOW.minus(Duration.ofDays(3)), NOW);
        jdbc.update("UPDATE profile_places SET rating = 4.5, review = '좋아요', review_version = 7, memo = '비밀 메모' WHERE review_id = ?", review);
        UUID recordId = jdbc.queryForObject("SELECT id FROM profile_places WHERE review_id = ?", UUID.class, review);
        UUID photo = insertMedia(author);
        jdbc.update("INSERT INTO profile_place_photos (profile_place_id, media_id, position) VALUES (?, ?, 1)", recordId, photo);

        JsonNode item = json.readTree(get(bearer(me), "").body()).get("items").get(0);

        assertThat(item.propertyNames()).containsExactlyInAnyOrder("kind", "place", "review");
        assertThat(item.get("kind").asString()).isEqualTo("review");
        assertThat(item.get("place").get("id").asString()).isEqualTo(reviewPlace.toString());
        JsonNode body = item.get("review");
        assertThat(body.propertyNames())
                .containsExactlyInAnyOrder("id", "rating", "text", "photos", "createdAt", "updatedAt", "version", "author", "placeId");
        assertThat(body.get("id").asString()).isEqualTo(review.toString());
        assertThat(body.get("rating").isNumber()).isTrue();
        assertThat(body.get("rating").decimalValue()).isEqualByComparingTo(new BigDecimal("4.5"));
        assertThat(body.get("text").asString()).isEqualTo("좋아요");
        assertThat(body.get("version").asString()).isEqualTo("7");
        assertThat(Instant.parse(body.get("createdAt").asString())).isEqualTo(NOW.minus(Duration.ofDays(3)));
        assertThat(Instant.parse(body.get("updatedAt").asString())).isEqualTo(NOW);
        assertThat(body.get("placeId").asString()).isEqualTo(reviewPlace.toString());
        assertThat(body.get("author").get("id").asString()).isEqualTo(author.toString());
        assertThat(body.get("photos").get(0).get("accessPath").asString())
                .isEqualTo("/representative-reviews/" + review + "/photos/" + photo);
    }

    @Test
    @DisplayName("별점만 있는 리뷰의 text는 null, 사진만 있는 리뷰의 rating은 null이다")
    void reviewNullFields() throws Exception {
        UUID author = followed("PUBLIC");
        UUID textless = insertReview(UUID.randomUUID(), author, insertPlace("A", "OPERATING"), "PUBLIC", NOW, NOW);
        jdbc.update("UPDATE profile_places SET rating = 3, review = NULL WHERE review_id = ?", textless);
        UUID ratingless = insertReview(UUID.randomUUID(), author, insertPlace("B", "OPERATING"), "PUBLIC", NOW.minusSeconds(1), NOW.minusSeconds(1));
        jdbc.update("UPDATE profile_places SET rating = NULL, review = NULL WHERE review_id = ?", ratingless);

        JsonNode items = json.readTree(get(bearer(me), "").body()).get("items");

        assertThat(items.get(0).get("review").get("text").isNull()).isTrue();
        assertThat(items.get(0).get("review").get("rating").decimalValue()).isEqualByComparingTo(new BigDecimal("3"));
        assertThat(items.get(1).get("review").get("rating").isNull()).isTrue();
    }

    @Nested
    @DisplayName("장소 요약")
    class PlaceSummaryFields {

        @Test
        @DisplayName("공용 필드와 viewer를 담고, 사진은 순번이 가장 앞선 공용 사진의 URL이다")
        void publicFields() throws Exception {
            owner.update("UPDATE places SET road_address = '서울 도로 1', lot_address = '서울 지번 1', sido = '서울특별시', sigungu = '마포구', "
                    + "eupmyeondong = '서교동', latitude = 37.55, longitude = 126.92 WHERE id = ?", place);
            insertPlacePhoto(place, 2, "places/second.webp");
            insertPlacePhoto(place, 1, "places/첫 사진.webp");
            insertPost(followed("PUBLIC"), place, NOW);

            JsonNode summary = json.readTree(get(bearer(me), "").body()).get("items").get(0).get("post").get("place");

            assertThat(summary.propertyNames()).containsExactlyInAnyOrder("id", "name", "roadAddress", "lotAddress", "region", "position",
                    "primaryCategory", "businessStatus", "photo", "viewer");
            assertThat(summary.get("name").asString()).isEqualTo("기본 장소");
            assertThat(summary.get("roadAddress").asString()).isEqualTo("서울 도로 1");
            assertThat(summary.get("lotAddress").asString()).isEqualTo("서울 지번 1");
            assertThat(summary.get("region").get("sido").asString()).isEqualTo("서울특별시");
            assertThat(summary.get("region").get("sigungu").asString()).isEqualTo("마포구");
            assertThat(summary.get("region").get("eupmyeondong").asString()).isEqualTo("서교동");
            assertThat(summary.get("position").get("latitude").asDouble()).isEqualTo(37.55);
            assertThat(summary.get("position").get("longitude").asDouble()).isEqualTo(126.92);
            assertThat(summary.get("primaryCategory").propertyNames()).containsExactlyInAnyOrder("code", "name", "iconCode");
            assertThat(summary.get("primaryCategory").get("code").asString()).isEqualTo("cafe");
            assertThat(summary.get("primaryCategory").get("iconCode").asString()).isEqualTo("coffee");
            assertThat(summary.get("businessStatus").asString()).isEqualTo("operating");
            assertThat(summary.get("photo").propertyNames()).containsExactly("url");
            assertThat(summary.get("photo").get("url").asString()).isEqualTo(PHOTO_BASE + "places/%EC%B2%AB%20%EC%82%AC%EC%A7%84.webp");
            assertThat(summary.get("viewer").propertyNames())
                    .containsExactlyInAnyOrder("savedByMe", "savedByFollowing", "savedProfileCount", "visitStatus");
        }

        @Test
        @DisplayName("주소와 행정구역이 모두 없으면 두 주소와 region은 null, 일부만 확인되면 나머지 단계만 null, 사진이 없으면 photo는 null이다")
        void nullableFields() throws Exception {
            UUID partial = insertPlace("일부", "OPERATING");
            owner.update("UPDATE places SET sigungu = '마포구' WHERE id = ?", partial);
            UUID author = followed("PUBLIC");
            insertPost(author, place, NOW);
            insertPost(author, partial, NOW.minusSeconds(1));

            JsonNode items = json.readTree(get(bearer(me), "").body()).get("items");
            JsonNode bare = items.get(0).get("post").get("place");
            JsonNode some = items.get(1).get("post").get("place");

            assertThat(bare.get("roadAddress").isNull()).isTrue();
            assertThat(bare.get("lotAddress").isNull()).isTrue();
            assertThat(bare.get("region").isNull()).isTrue();
            assertThat(bare.get("photo").isNull()).isTrue();
            assertThat(some.get("region").get("sido").isNull()).isTrue();
            assertThat(some.get("region").get("sigungu").asString()).isEqualTo("마포구");
            assertThat(some.get("region").get("eupmyeondong").isNull()).isTrue();
        }

        @Test
        @DisplayName("폐업과 휴업 장소의 콘텐츠도 피드에 나오고 businessStatus는 closed, temporarilyClosed다")
        void closedPlacesStay() throws Exception {
            UUID author = followed("PUBLIC");
            insertPost(author, insertPlace("폐업", "CLOSED"), NOW);
            insertReview(UUID.randomUUID(), author, insertPlace("휴업", "TEMPORARILY_CLOSED"), "PUBLIC", NOW.minusSeconds(1), NOW.minusSeconds(1));

            JsonNode items = json.readTree(get(bearer(me), "").body()).get("items");

            assertThat(items.size()).isEqualTo(2);
            assertThat(items.get(0).get("post").get("place").get("businessStatus").asString()).isEqualTo("closed");
            assertThat(items.get(1).get("place").get("businessStatus").asString()).isEqualTo("temporarilyClosed");
        }
    }

    @Nested
    @DisplayName("viewer")
    class Viewer {

        @Test
        @DisplayName("내 기록이 없으면 savedByMe false, visitStatus null, 저장이 없으면 savedProfileCount 0, savedByFollowing false")
        void noRecords() throws Exception {
            insertPost(followed("PUBLIC"), place, NOW);

            JsonNode viewer = firstPlaceViewer();

            assertThat(viewer.get("savedByMe").asBoolean()).isFalse();
            assertThat(viewer.get("savedByFollowing").asBoolean()).isFalse();
            assertThat(viewer.get("savedProfileCount").asLong()).isZero();
            assertThat(viewer.get("visitStatus").isNull()).isTrue();
        }

        /** plasurf-docs PR #13: 내 저장은 내 기록의 공개 범위와 노출 제한에 관계없이 센다. */
        @Test
        @DisplayName("나만 보기로 저장했고 내 프로필이 노출 제한 중이어도 savedByMe는 true이고 저장 수에 나를 센다. visitStatus는 내 방문 상태다")
        void countsMyOwnSave() throws Exception {
            insertRecord(me, place, "PRIVATE", true, "WANT_TO_VISIT");
            restrict("PROFILE", me, null);
            insertPost(followed("PUBLIC"), place, NOW);

            JsonNode viewer = firstPlaceViewer();

            assertThat(viewer.get("savedByMe").asBoolean()).isTrue();
            assertThat(viewer.get("savedProfileCount").asLong()).isEqualTo(1);
            assertThat(viewer.get("visitStatus").asString()).isEqualTo("wantToGo");
            assertThat(viewer.get("savedByFollowing").asBoolean()).as("자기 자신은 팔로우할 수 없다").isFalse();
        }

        @Test
        @DisplayName("저장 없이 방문 상태만 있으면 savedByMe false, visitStatus visited. 방문 상태 NONE이면 null")
        void visitStatusWithoutSave() throws Exception {
            UUID other = insertPlace("다른 장소", "OPERATING");
            insertRecord(me, place, "PUBLIC", false, "VISITED");
            insertRecord(me, other, "PUBLIC", true, "NONE");
            UUID author = followed("PUBLIC");
            insertPost(author, place, NOW);
            insertPost(author, other, NOW.minusSeconds(1));

            JsonNode items = json.readTree(get(bearer(me), "").body()).get("items");

            assertThat(items.get(0).get("post").get("place").get("viewer").get("savedByMe").asBoolean()).isFalse();
            assertThat(items.get(0).get("post").get("place").get("viewer").get("visitStatus").asString()).isEqualTo("visited");
            assertThat(items.get(1).get("post").get("place").get("viewer").get("savedByMe").asBoolean()).isTrue();
            assertThat(items.get(1).get("post").get("place").get("viewer").get("visitStatus").isNull()).isTrue();
        }

        @Test
        @DisplayName("저장 수는 내가 볼 수 있는 저장만 센다: 공개 프로필의 전체 공개, 나를 친한 친구로 지정한 친한 친구 공개, 팔로우한 비공개 프로필")
        void countsOnlyVisibleSaves() throws Exception {
            insertRecord(activeProfile("PUBLIC"), place, "PUBLIC", true, "NONE");
            UUID designatedMe = activeProfile("PUBLIC");
            closeFriend(designatedMe, me);
            insertRecord(designatedMe, place, "CLOSE_FRIENDS", true, "NONE");
            UUID privateFollowed = followed("PRIVATE");
            insertRecord(privateFollowed, place, "PUBLIC", true, "NONE");

            UUID notDesignated = followed("PUBLIC");
            closeFriend(me, notDesignated);
            insertRecord(notDesignated, place, "CLOSE_FRIENDS", true, "NONE");
            insertRecord(activeProfile("PRIVATE"), place, "PUBLIC", true, "NONE");
            insertRecord(activeProfile("PUBLIC"), place, "PRIVATE", true, "NONE");
            insertRecord(activeProfile("PUBLIC"), place, "PUBLIC", false, "VISITED");
            UUID blocked = activeProfile("PUBLIC");
            block(blocked, me);
            insertRecord(blocked, place, "PUBLIC", true, "NONE");
            UUID restricted = activeProfile("PUBLIC");
            restrict("PROFILE", restricted, null);
            insertRecord(restricted, place, "PUBLIC", true, "NONE");
            UUID withdrawing = insertProfile(insertAccount("WITHDRAWAL_PENDING"), true, "PUBLIC");
            insertRecord(withdrawing, place, "PUBLIC", true, "NONE");
            UUID privateClose = activeProfile("PRIVATE");
            closeFriend(privateClose, me);
            insertRecord(privateClose, place, "CLOSE_FRIENDS", true, "NONE");
            insertPost(followed("PUBLIC"), place, NOW);

            JsonNode viewer = firstPlaceViewer();

            assertThat(viewer.get("savedProfileCount").asLong()).isEqualTo(3);
        }

        @Test
        @DisplayName("savedByFollowing은 내가 팔로우하고 볼 수 있는 저장이 있을 때만 참이다")
        void savedByFollowing() throws Exception {
            UUID onlyStranger = insertPlace("남만 저장", "OPERATING");
            insertRecord(activeProfile("PUBLIC"), onlyStranger, "PUBLIC", true, "NONE");
            UUID onlyHidden = insertPlace("지인의 나만 보기", "OPERATING");
            insertRecord(followed("PUBLIC"), onlyHidden, "PRIVATE", true, "NONE");
            UUID friendSaved = insertPlace("지인 저장", "OPERATING");
            insertRecord(followed("PRIVATE"), friendSaved, "PUBLIC", true, "NONE");
            UUID author = followed("PUBLIC");
            insertPost(author, onlyStranger, NOW);
            insertPost(author, onlyHidden, NOW.minusSeconds(1));
            insertPost(author, friendSaved, NOW.minusSeconds(2));

            JsonNode items = json.readTree(get(bearer(me), "").body()).get("items");

            assertThat(items.get(0).get("post").get("place").get("viewer").get("savedByFollowing").asBoolean()).isFalse();
            assertThat(items.get(0).get("post").get("place").get("viewer").get("savedProfileCount").asLong()).isEqualTo(1);
            assertThat(items.get(1).get("post").get("place").get("viewer").get("savedByFollowing").asBoolean()).isFalse();
            assertThat(items.get(2).get("post").get("place").get("viewer").get("savedByFollowing").asBoolean()).isTrue();
        }

        private JsonNode firstPlaceViewer() throws Exception {
            return json.readTree(get(bearer(me), "").body()).get("items").get(0).get("post").get("place").get("viewer");
        }
    }

    @Nested
    @DisplayName("열람 조건")
    class Visibility {

        @Test
        @DisplayName("팔로우하지 않은 프로필, 나만 팔로우하는 쪽의 콘텐츠는 나오지 않는다")
        void onlyFollowedProfiles() throws Exception {
            UUID stranger = activeProfile("PUBLIC");
            insertPost(stranger, place, NOW);
            insertReview(UUID.randomUUID(), stranger, place, "PUBLIC", NOW, NOW);
            UUID followsMe = activeProfile("PUBLIC");
            follow(followsMe, me);
            insertPost(followsMe, place, NOW);

            assertThat(feedEntries()).isEmpty();
        }

        @Test
        @DisplayName("팔로우한 비공개 프로필의 게시글과 전체 공개 리뷰는 나온다. 팔로우 이전 콘텐츠도 나온다")
        void privateProfileIFollow() throws Exception {
            UUID author = followed("PRIVATE");
            UUID post = insertPost(author, place, NOW.minus(Duration.ofDays(400)));
            UUID review = insertReview(UUID.randomUUID(), author, insertPlace("A", "OPERATING"), "PUBLIC", NOW, NOW);

            assertThat(feedEntries()).containsExactly("review:" + review, "post:" + post);
        }

        @Test
        @DisplayName("친한 친구 공개 리뷰는 작성자가 나를 친한 친구로 지정했을 때만 나온다. 내가 작성자를 지정한 것은 해당하지 않는다")
        void closeFriendsReviewDirection() throws Exception {
            UUID designatedMe = followed("PUBLIC");
            closeFriend(designatedMe, me);
            UUID shown = insertReview(UUID.randomUUID(), designatedMe, insertPlace("A", "OPERATING"), "CLOSE_FRIENDS", NOW, NOW);
            UUID iDesignated = followed("PUBLIC");
            closeFriend(me, iDesignated);
            insertReview(UUID.randomUUID(), iDesignated, insertPlace("B", "OPERATING"), "CLOSE_FRIENDS", NOW, NOW);
            UUID privateDesignatedMe = followed("PRIVATE");
            closeFriend(privateDesignatedMe, me);
            UUID shownPrivate = insertReview(id(1), privateDesignatedMe, insertPlace("C", "OPERATING"), "CLOSE_FRIENDS",
                    NOW.minusSeconds(1), NOW.minusSeconds(1));

            assertThat(feedEntries()).containsExactly("review:" + shown, "review:" + shownPrivate);
        }

        @Test
        @DisplayName("나만 보기 리뷰와 삭제된 리뷰(리뷰 없는 기록)는 나오지 않는다")
        void privateAndDeletedReviews() throws Exception {
            UUID author = followed("PUBLIC");
            insertReview(UUID.randomUUID(), author, insertPlace("A", "OPERATING"), "PRIVATE", NOW, NOW);
            insertRecord(author, insertPlace("B", "OPERATING"), "PUBLIC", true, "VISITED");

            assertThat(feedEntries()).isEmpty();
        }

        @Test
        @DisplayName("작성자 프로필 삭제, 계정 탈퇴 예약, 프로필 노출 제한이면 그 프로필의 게시글과 리뷰가 모두 빠진다")
        void hiddenAuthors() throws Exception {
            UUID deleted = followed("PUBLIC");
            insertPost(deleted, place, NOW);
            insertReview(UUID.randomUUID(), deleted, insertPlace("A", "OPERATING"), "PUBLIC", NOW, NOW);
            jdbc.update("UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, nickname = NULL, visibility = NULL, "
                    + "deleted_at = ? WHERE id = ?", ts(NOW), deleted);
            UUID withdrawing = insertProfile(insertAccount("WITHDRAWAL_PENDING"), true, "PUBLIC");
            follow(me, withdrawing);
            insertPost(withdrawing, place, NOW);
            insertReview(UUID.randomUUID(), withdrawing, insertPlace("B", "OPERATING"), "PUBLIC", NOW, NOW);
            UUID restricted = followed("PUBLIC");
            restrict("PROFILE", restricted, null);
            insertPost(restricted, place, NOW);
            insertReview(UUID.randomUUID(), restricted, insertPlace("C", "OPERATING"), "PUBLIC", NOW, NOW);

            assertThat(feedEntries()).isEmpty();
        }

        @Test
        @DisplayName("게시글이나 리뷰에 진행 중인 노출 제한이 있으면 그 콘텐츠만 빠지고, 끝난 제한은 막지 않는다")
        void restrictedContent() throws Exception {
            UUID author = followed("PUBLIC");
            UUID restrictedPost = insertPost(author, place, NOW);
            restrict("POST", restrictedPost, null);
            UUID restrictedReview = insertReview(UUID.randomUUID(), author, insertPlace("A", "OPERATING"), "PUBLIC", NOW, NOW);
            restrict("REPRESENTATIVE_REVIEW", restrictedReview, null);
            UUID releasedPost = insertPost(author, place, NOW.minusSeconds(1));
            restrict("POST", releasedPost, NOW.minus(Duration.ofDays(1)));
            UUID visibleReview = insertReview(UUID.randomUUID(), author, insertPlace("B", "OPERATING"), "PUBLIC", NOW.minusSeconds(2),
                    NOW.minusSeconds(2));

            assertThat(feedEntries()).containsExactly("post:" + releasedPost, "review:" + visibleReview);
        }

        /** 차단을 기록하면 팔로우가 정리되지만(data-model profile_blocks), 남은 팔로우 행이 있어도 차단이 막는지 본다. */
        @Test
        @DisplayName("어느 방향의 차단이든 팔로우 행이 남아 있어도 게시글과 리뷰가 빠진다")
        void blockedEitherWay() throws Exception {
            UUID iBlocked = followed("PUBLIC");
            block(me, iBlocked);
            insertPost(iBlocked, place, NOW);
            insertReview(UUID.randomUUID(), iBlocked, insertPlace("A", "OPERATING"), "PUBLIC", NOW, NOW);
            UUID blockedMe = followed("PUBLIC");
            block(blockedMe, me);
            insertPost(blockedMe, place, NOW);
            insertReview(UUID.randomUUID(), blockedMe, insertPlace("B", "OPERATING"), "PUBLIC", NOW, NOW);

            assertThat(feedEntries()).isEmpty();
        }

        @Test
        @DisplayName("삭제된 게시글은 나오지 않는다")
        void deletedPost() throws Exception {
            UUID author = followed("PUBLIC");
            UUID kept = insertPost(author, place, NOW.minusSeconds(1));
            UUID removed = insertPost(author, place, NOW);
            jdbc.update("DELETE FROM posts WHERE id = ?", removed);

            assertThat(feedEntries()).containsExactly("post:" + kept);
        }

        @Test
        @DisplayName("같은 계정의 다른 프로필을 팔로우하면 그 프로필의 콘텐츠도 다른 회원처럼 나온다. 나만 보기는 빠진다")
        void siblingProfile() throws Exception {
            UUID sibling = insertProfile(meAccount, false, "PUBLIC");
            follow(me, sibling);
            UUID post = insertPost(sibling, place, NOW);
            insertReview(UUID.randomUUID(), sibling, insertPlace("A", "OPERATING"), "PRIVATE", NOW, NOW);

            assertThat(feedEntries()).containsExactly("post:" + post);
        }

        private List<String> feedEntries() throws Exception {
            return entries(json.readTree(get(bearer(me), "").body()).get("items"));
        }
    }

    @Test
    @DisplayName("두 번 불러도 같은 응답이다")
    void sameResultTwice() throws Exception {
        UUID author = followed("PUBLIC");
        insertPost(author, place, NOW);
        insertReview(UUID.randomUUID(), author, insertPlace("A", "OPERATING"), "PUBLIC", NOW, NOW);

        JsonNode first = json.readTree(get(bearer(me), "").body());
        JsonNode second = json.readTree(get(bearer(me), "").body());

        assertThat(second).isEqualTo(first);
    }

    @Test
    @DisplayName("토큰이 없으면 limit과 cursor가 잘못돼도 401, 토큰의 프로필이 삭제됐으면 409. 오류에도 캐시 금지 헤더가 붙는다")
    void followsMemberRules() throws Exception {
        UUID deleted = insertProfile(meAccount, false, "PUBLIC");
        jdbc.update("UPDATE profiles SET status = 'DELETED', username = NULL, nickname = NULL, visibility = NULL, deleted_at = ? WHERE id = ?",
                ts(NOW), deleted);

        assertError(get(null, ""), 401, "AUTHENTICATION_REQUIRED");
        assertError(get(null, "limit=0&cursor=!!!"), 401, "AUTHENTICATION_REQUIRED");
        assertError(get(bearer(deleted), ""), 409, "PROFILE_UNAVAILABLE");
    }

    private static final String HOME = "GET /feed/home";

    private static UUID id(int n) {
        return UUID.fromString("00000000-0000-7000-8000-%012d".formatted(n));
    }

    /** 항목을 "kind:콘텐츠 ID"로 줄여 순서를 비교한다. */
    private static List<String> entries(JsonNode items) {
        List<String> entries = new ArrayList<>();
        items.forEach(item -> entries.add(item.get("kind").asString() + ":"
                + (item.get("kind").asString().equals("post") ? item.get("post").get("id") : item.get("review").get("id")).asString()));
        return entries;
    }

    /** 내 프로필에 발급된 것처럼 만든 커서. */
    private String envelope(String route, String key) {
        String envelope = "{\"v\":1,\"r\":\"" + route + "\",\"c\":{},\"p\":\"" + me + "\",\"k\":" + key + "}";
        return Base64.getUrlEncoder().withoutPadding().encodeToString(envelope.getBytes(StandardCharsets.UTF_8));
    }

    /** @param kindJson kind 자리에 그대로 넣을 JSON 값(따옴표 포함) */
    private String feedCursor(String activityAt, String kindJson) {
        return envelope(HOME, "{\"activityAt\":\"" + activityAt + "\",\"kind\":" + kindJson + ",\"id\":\"" + id(1) + "\"}");
    }

    private HttpResponse<String> get(String authorization, String query) throws Exception {
        String uri = "http://localhost:" + port + FEED + (query.isEmpty() ? "" : "?" + query);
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
        return insertProfile(insertAccount("ACTIVE"), true, visibility);
    }

    /** 내가 팔로우하는 새 프로필 */
    private UUID followed(String visibility) {
        UUID profile = activeProfile(visibility);
        follow(me, profile);
        return profile;
    }

    private void follow(UUID follower, UUID followed) {
        jdbc.update("INSERT INTO follows (follower_profile_id, followed_profile_id, created_at) VALUES (?, ?, ?)", follower, followed, ts(NOW));
    }

    /** designator가 friend를 친한 친구로 지정한다. 팔로우 중인 프로필만 지정할 수 있어 팔로우가 없으면 만든다. */
    private void closeFriend(UUID designator, UUID friend) {
        int updated = jdbc.update("UPDATE follows SET close_friend_at = ? WHERE follower_profile_id = ? AND followed_profile_id = ?",
                ts(NOW), designator, friend);
        if (updated == 0) {
            jdbc.update("INSERT INTO follows (follower_profile_id, followed_profile_id, close_friend_at, created_at) VALUES (?, ?, ?, ?)",
                    designator, friend, ts(NOW), ts(NOW));
        }
    }

    private void block(UUID blocker, UUID blocked) {
        jdbc.update("INSERT INTO profile_blocks (blocker_profile_id, blocked_profile_id, created_at) VALUES (?, ?, ?)", blocker, blocked, ts(NOW));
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

    private UUID insertProfile(UUID account, boolean isDefault, String visibility) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', ?, ?, ?, ?, ?)", id, account, isDefault, username(id), visibility, ts(NOW), ts(NOW));
        return id;
    }

    private static String username(UUID profile) {
        return "u" + profile.toString().substring(24);
    }

    /** 장소, 카테고리, 공용 사진은 관리자 백엔드가 쓰는 테이블이라 회원 계정은 읽기만 한다. 스키마 소유 계정으로 넣는다. */
    private UUID insertCategory(String code, String name, String iconCode) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO place_categories (id, code, name, icon_code, active, created_at, updated_at) VALUES (?, ?, ?, ?, true, ?, ?)",
                id, code, name, iconCode, ts(NOW), ts(NOW));
        return id;
    }

    private UUID insertPlace(String name, String businessStatus) {
        UUID id = UUID.randomUUID();
        boolean verified = !businessStatus.equals("OPERATING");
        owner.update("INSERT INTO places (id, name, business_status, business_status_source, business_status_verified_at, latitude, longitude, "
                        + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, 37.5, 127.0, ?, ?)",
                id, name, businessStatus, verified ? "테스트" : null, verified ? ts(NOW) : null, ts(NOW), ts(NOW));
        owner.update("INSERT INTO place_category_assignments (place_id, category_id, is_primary) VALUES (?, ?, true)", id, category);
        return id;
    }

    private void insertPlacePhoto(UUID placeId, int position, String storageKey) {
        owner.update("INSERT INTO place_photos (id, place_id, position, storage_key, created_at) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID(), placeId, position, storageKey, ts(NOW));
    }

    private UUID insertPost(UUID author, UUID placeId, Instant createdAt) {
        return insertPost(UUID.randomUUID(), author, placeId, createdAt, createdAt);
    }

    private UUID insertPost(UUID id, UUID author, UUID placeId, Instant createdAt, Instant updatedAt) {
        jdbc.update("INSERT INTO posts (id, author_profile_id, place_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?)",
                id, author, placeId, ts(createdAt), ts(updatedAt));
        return id;
    }

    /** 대표 리뷰가 있는 기록. 별점 5, 본문 "리뷰", 버전 1로 넣는다. @return 리뷰 ID */
    private UUID insertReview(UUID reviewId, UUID profile, UUID placeId, String visibility, Instant createdAt, Instant updatedAt) {
        jdbc.update("INSERT INTO profile_places (id, profile_id, place_id, status, visibility, review_id, review_version, rating, review, "
                        + "review_created_at, review_updated_at, created_at, updated_at) VALUES (?, ?, ?, 'NONE', ?, ?, 1, 5, '리뷰', ?, ?, ?, ?)",
                UUID.randomUUID(), profile, placeId, visibility, reviewId, ts(createdAt), ts(updatedAt), ts(NOW), ts(NOW));
        return reviewId;
    }

    /** 리뷰 없는 기록 */
    private void insertRecord(UUID profile, UUID placeId, String visibility, boolean saved, String status) {
        jdbc.update("INSERT INTO profile_places (id, profile_id, place_id, saved_at, status, visibility, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), profile, placeId, saved ? ts(NOW) : null, status, visibility, ts(NOW), ts(NOW));
    }

    private UUID insertMedia(UUID ownerProfile) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO media (id, owner_profile_id, storage_key, content_type, size_bytes, status, upload_expires_at, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'image/webp', 1024, 'READY', ?, ?, ?)", id, ownerProfile, "media/" + id, ts(NOW), ts(NOW), ts(NOW));
        return id;
    }

    /**
     * 노출 제한은 관리자 백엔드가 쓰는 테이블이라 스키마 소유 계정으로 넣는다. subject는 테스트에서 쓰지 않아 내 프로필로 둔다.
     *
     * @param targetType PROFILE, POST, REPRESENTATIVE_REVIEW
     * @param endedAt 끝난 제한이면 종료 시각, 진행 중이면 null
     */
    private void restrict(String targetType, UUID targetId, Instant endedAt) {
        if (admin == null) {
            admin = UUID.randomUUID();
            owner.update("INSERT INTO admin_accounts (id, email, password_hash, status, created_at, updated_at, activated_at) "
                    + "VALUES (?, ?, 'x', 'ACTIVE', ?, ?, ?)", admin, admin + "@admin.example.com", ts(NOW), ts(NOW), ts(NOW));
        }
        owner.update("INSERT INTO moderation_actions (id, target_type, target_id, subject_profile_id, action_type, reason_text, actor_admin_id, "
                        + "created_at, ended_at, retain_until) VALUES (?, ?, ?, ?, 'RESTRICT_VISIBILITY', '테스트', ?, ?, ?, ?)",
                UUID.randomUUID(), targetType, targetId, me, admin, ts(NOW.minus(Duration.ofDays(2))),
                endedAt == null ? null : ts(endedAt), endedAt == null ? null : ts(endedAt.plus(Duration.ofDays(90))));
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        jdbc.update("DELETE FROM post_photos");
        jdbc.update("DELETE FROM profile_place_photos");
        jdbc.update("DELETE FROM posts");
        jdbc.update("DELETE FROM profile_places");
        owner.update("DELETE FROM place_photos");
        owner.update("DELETE FROM place_category_assignments");
        owner.update("DELETE FROM place_categories");
        owner.update("DELETE FROM places");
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
