package com.plasurf.api.record.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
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
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 내 장소 기록 목록 API를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/places-and-records.md "내 장소 기록 목록 조회"(PR #15: 정렬, q 기준), "장소 응답 형식",
 *       "장소 기록과 대표 리뷰 응답 형식", design/api/README.md "페이지 조회", policies/product-policy.md "공통 입력 기준",
 *       design/api/openapi/member/records.yaml listMyPlaceRecords, PlaceRecordPage, components.yaml PlaceRecord, OwnReview, PlaceSummary,
 *       design/data-model.md profile_places
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("내 장소 기록 목록 API")
class MyPlaceRecordsControllerTest {

    static final Instant NOW = FixedTestClock.NOW;
    private static final String RECORDS = "/api/v1/me/place-records";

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

    @BeforeEach
    void setUp() {
        clear();
        meAccount = insertAccount();
        me = insertProfile(meAccount, true);
        category = UUID.randomUUID();
        owner.update("INSERT INTO place_categories (id, code, name, icon_code, active, created_at, updated_at) VALUES (?, 'cafe', '카페', 'coffee', true, ?, ?)",
                category, ts(NOW), ts(NOW));
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("기록이 없으면 items는 빈 배열, nextCursor는 null이고 캐시 금지 헤더가 붙는다")
    void emptyList() throws Exception {
        HttpResponse<String> res = get(bearer(me), "view=all");

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        JsonNode body = json.readTree(res.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
        assertThat(body.get("items").isArray()).isTrue();
        assertThat(body.get("items").size()).isZero();
        assertThat(body.get("nextCursor").isNull()).isTrue();
    }

    @Test
    @DisplayName("항목은 { place: PlaceSummary, record: PlaceRecord }이고 record는 본인 기록의 모든 필드, 대표 리뷰는 OwnReview 모양이다")
    void itemShape() throws Exception {
        UUID placeId = insertPlace("성수 카페", "OPERATING");
        UUID reviewId = UUID.randomUUID();
        UUID recordId = row(placeId).saved(NOW.minusSeconds(60), "heart").memo("비밀 메모").status("VISITED").visibility("CLOSE_FRIENDS")
                .review(reviewId).insert();
        jdbc.update("UPDATE profile_places SET rating = 4.5, review = '좋아요', review_version = 3 WHERE id = ?", recordId);
        UUID first = insertMedia(me);
        UUID second = insertMedia(me);
        jdbc.update("INSERT INTO profile_place_photos (profile_place_id, media_id, position) VALUES (?, ?, 2), (?, ?, 1)", recordId, first, recordId, second);

        JsonNode item = json.readTree(get(bearer(me), "view=all").body()).get("items").get(0);

        assertThat(item.propertyNames()).containsExactlyInAnyOrder("place", "record");
        JsonNode place = item.get("place");
        assertThat(place.propertyNames()).containsExactlyInAnyOrder("id", "name", "roadAddress", "lotAddress", "region", "position",
                "primaryCategory", "businessStatus", "photo", "viewer");
        assertThat(place.get("id").asString()).isEqualTo(placeId.toString());
        assertThat(place.get("name").asString()).isEqualTo("성수 카페");
        assertThat(place.get("viewer").get("savedByMe").asBoolean()).isTrue();
        assertThat(place.get("viewer").get("visitStatus").asString()).isEqualTo("visited");
        assertThat(place.get("viewer").get("savedProfileCount").asInt()).isEqualTo(1);
        JsonNode record = item.get("record");
        assertThat(record.propertyNames()).containsExactlyInAnyOrder("placeId", "saved", "savedPlaceIconCode", "memo", "visitStatus",
                "visibility", "representativeReview");
        assertThat(record.get("placeId").asString()).isEqualTo(placeId.toString());
        assertThat(record.get("saved").asBoolean()).isTrue();
        assertThat(record.get("savedPlaceIconCode").asString()).isEqualTo("heart");
        assertThat(record.get("memo").asString()).isEqualTo("비밀 메모");
        assertThat(record.get("visitStatus").asString()).isEqualTo("visited");
        assertThat(record.get("visibility").asString()).isEqualTo("closeFriends");
        JsonNode review = record.get("representativeReview");
        assertThat(review.propertyNames()).containsExactlyInAnyOrder("id", "rating", "text", "photos", "createdAt", "updatedAt", "version",
                "restricted");
        assertThat(review.get("id").asString()).isEqualTo(reviewId.toString());
        assertThat(review.get("rating").decimalValue()).isEqualByComparingTo(new BigDecimal("4.5"));
        assertThat(review.get("text").asString()).isEqualTo("좋아요");
        assertThat(review.get("version").isString()).isTrue();
        assertThat(review.get("version").asString()).isEqualTo("3");
        assertThat(review.get("restricted").asBoolean()).isFalse();
        assertThat(Instant.parse(review.get("createdAt").asString())).isEqualTo(NOW.minus(Duration.ofDays(2)));
        assertThat(Instant.parse(review.get("updatedAt").asString())).isEqualTo(NOW.minus(Duration.ofDays(1)));
        assertThat(review.get("photos").size()).isEqualTo(2);
        assertThat(review.get("photos").get(0).get("id").asString()).isEqualTo(second.toString());
        assertThat(review.get("photos").get(0).get("accessPath").asString())
                .isEqualTo("/representative-reviews/" + reviewId + "/photos/" + second);
        assertThat(review.get("photos").get(1).get("id").asString()).isEqualTo(first.toString());
    }

    @Test
    @DisplayName("저장만 한 기록: saved true, 아이콘이 없으면 savedPlaceIconCode null, 메모와 방문 상태와 리뷰는 null")
    void savedOnlyRecordFields() throws Exception {
        UUID placeId = insertPlace("저장만", "OPERATING");
        row(placeId).saved(NOW, null).insert();

        JsonNode record = json.readTree(get(bearer(me), "view=saved").body()).get("items").get(0).get("record");

        assertThat(record.get("saved").asBoolean()).isTrue();
        assertThat(record.get("savedPlaceIconCode").isNull()).isTrue();
        assertThat(record.get("memo").isNull()).isTrue();
        assertThat(record.get("visitStatus").isNull()).isTrue();
        assertThat(record.get("visibility").asString()).isEqualTo("public");
        assertThat(record.get("representativeReview").isNull()).isTrue();
    }

    @Nested
    @DisplayName("view")
    class Views {

        private UUID savedOnly;
        private UUID memoOnly;
        private UUID statusOnly;
        private UUID reviewOnly;
        private UUID unsavedWithMemo;
        private UUID savedWithMemo;

        /**
         * 각 기록은 한 가지 이유로만 집합에 든다. 아무것도 없는 기록(공개 범위만 바꾼 기록)은 어느 view에도 없다.
         * 수정 시각을 모두 다르게 해 순서까지 함께 본다.
         */
        @BeforeEach
        void records() {
            savedOnly = insertPlace("저장만", "OPERATING");
            row(savedOnly).saved(NOW.minusSeconds(10), "star").updatedAt(NOW.minusSeconds(1)).insert();
            memoOnly = insertPlace("메모만", "OPERATING");
            row(memoOnly).memo("메모").updatedAt(NOW.minusSeconds(2)).insert();
            statusOnly = insertPlace("방문 상태만", "OPERATING");
            row(statusOnly).status("WANT_TO_VISIT").updatedAt(NOW.minusSeconds(3)).insert();
            reviewOnly = insertPlace("리뷰만", "OPERATING");
            row(reviewOnly).review(UUID.randomUUID()).updatedAt(NOW.minusSeconds(4)).insert();
            unsavedWithMemo = insertPlace("저장 해제 뒤 메모", "OPERATING");
            row(unsavedWithMemo).memo("남은 메모").visibility("PRIVATE").updatedAt(NOW.minusSeconds(5)).insert();
            savedWithMemo = insertPlace("저장과 메모", "OPERATING");
            row(savedWithMemo).saved(NOW.minusSeconds(20), null).memo("메모").updatedAt(NOW.minusSeconds(6)).insert();
            row(insertPlace("빈 기록", "OPERATING")).visibility("CLOSE_FRIENDS").updatedAt(NOW).insert();
        }

        @Test
        @DisplayName("saved는 저장 시각이 있는 기록만 준다")
        void saved() throws Exception {
            assertThat(placeIds(get(bearer(me), "view=saved"))).containsExactly(savedOnly, savedWithMemo);
        }

        @Test
        @DisplayName("recorded는 메모, 방문 상태, 리뷰 중 하나라도 있는 기록이고 저장 해제 뒤 메모만 남은 기록도 든다")
        void recorded() throws Exception {
            assertThat(placeIds(get(bearer(me), "view=recorded")))
                    .containsExactly(memoOnly, statusOnly, reviewOnly, unsavedWithMemo, savedWithMemo);
        }

        @Test
        @DisplayName("all은 두 집합의 합이고 저장과 기록이 모두 있는 장소도 한 번만 나온다")
        void all() throws Exception {
            assertThat(placeIds(get(bearer(me), "view=all")))
                    .containsExactly(savedOnly, memoOnly, statusOnly, reviewOnly, unsavedWithMemo, savedWithMemo);
        }
    }

    @Nested
    @DisplayName("정렬")
    class Order {

        /** 저장 시각 순서와 기록 수정 시각 순서를 반대로 놓아, 각 view가 어느 시각으로 정렬하는지 구분한다. 같은 시각은 ID로 가른다. */
        @Test
        @DisplayName("saved는 저장 시각 내림차순, 같으면 장소 ID 내림차순이다")
        void savedBySavedAt() throws Exception {
            UUID a = insertPlace(id(1), "A", "OPERATING");
            UUID b = insertPlace(id(2), "B", "OPERATING");
            UUID c = insertPlace(id(3), "C", "OPERATING");
            row(a).saved(NOW, null).updatedAt(NOW.minusSeconds(30)).insert();
            row(b).saved(NOW.minusSeconds(60), null).updatedAt(NOW).insert();
            row(c).saved(NOW, null).updatedAt(NOW.minusSeconds(90)).insert();

            assertThat(placeIds(get(bearer(me), "view=saved"))).containsExactly(c, a, b);
        }

        @Test
        @DisplayName("recorded와 all은 기록 수정 시각 내림차순, 같으면 장소 ID 내림차순이다. 저장 시각과 리뷰 변경 시각은 순서에 쓰지 않는다")
        void recordedAndAllByUpdatedAt() throws Exception {
            UUID a = insertPlace(id(1), "A", "OPERATING");
            UUID b = insertPlace(id(2), "B", "OPERATING");
            UUID c = insertPlace(id(3), "C", "OPERATING");
            UUID d = insertPlace(id(4), "D", "OPERATING");
            row(a).saved(NOW.minusSeconds(300), null).memo("a").updatedAt(NOW).insert();
            row(b).saved(NOW, null).memo("b").updatedAt(NOW.minusSeconds(60)).insert();
            row(c).review(UUID.randomUUID()).updatedAt(NOW).insert();
            row(d).status("VISITED").updatedAt(NOW.minusSeconds(120)).insert();

            assertThat(placeIds(get(bearer(me), "view=recorded"))).containsExactly(c, a, b, d);
            assertThat(placeIds(get(bearer(me), "view=all"))).containsExactly(c, a, b, d);
        }

        @Test
        @DisplayName("limit 2로 끝까지 넘기면 같은 시각이 섞여 있어도 중복과 누락 없이 정렬 순서대로 모두 나오고, 마지막 nextCursor는 null이다")
        void pagesThroughWithoutGapsOrDuplicates() throws Exception {
            List<UUID> expected = new ArrayList<>();
            for (int n : new int[] {9, 5, 8, 3, 7}) {
                expected.add(insertPlace(id(n), "P" + n, "OPERATING"));
            }
            row(expected.get(0)).saved(NOW, null).updatedAt(NOW).insert();
            row(expected.get(1)).memo("m").updatedAt(NOW).insert();
            row(expected.get(2)).status("VISITED").updatedAt(NOW.minusSeconds(1)).insert();
            row(expected.get(3)).saved(NOW, null).updatedAt(NOW.minusSeconds(1)).insert();
            row(expected.get(4)).review(UUID.randomUUID()).updatedAt(NOW.minusSeconds(2)).insert();

            List<Integer> sizes = new ArrayList<>();
            List<UUID> seen = pageThrough("view=all&limit=2", sizes);

            assertThat(sizes).containsExactly(2, 2, 1);
            assertThat(seen).containsExactlyElementsOf(expected);
        }

        @Test
        @DisplayName("saved도 limit 1로 끝까지 넘기면 저장 시각 순서대로 모두 나온다")
        void pagesThroughSaved() throws Exception {
            UUID a = insertPlace(id(1), "A", "OPERATING");
            UUID b = insertPlace(id(2), "B", "OPERATING");
            UUID c = insertPlace(id(3), "C", "OPERATING");
            row(a).saved(NOW, null).updatedAt(NOW.minusSeconds(60)).insert();
            row(b).saved(NOW.minusSeconds(60), null).updatedAt(NOW).insert();
            row(c).saved(NOW, null).updatedAt(NOW.minusSeconds(120)).insert();

            List<Integer> sizes = new ArrayList<>();
            List<UUID> seen = pageThrough("view=saved&limit=1", sizes);

            assertThat(sizes).containsExactly(1, 1, 1);
            assertThat(seen).containsExactly(c, a, b);
        }

        @Test
        @DisplayName("limit은 기본 20이고 정확히 limit건이면 nextCursor는 null이다")
        void limitDefaultAndExact() throws Exception {
            for (int i = 0; i < 21; i++) {
                row(insertPlace("P" + i, "OPERATING")).saved(NOW.minusSeconds(i), null).insert();
            }

            JsonNode byDefault = json.readTree(get(bearer(me), "view=saved").body());
            JsonNode exact = json.readTree(get(bearer(me), "view=saved&limit=21").body());

            assertThat(byDefault.get("items").size()).isEqualTo(20);
            assertThat(byDefault.get("nextCursor").isNull()).isFalse();
            assertThat(exact.get("items").size()).isEqualTo(21);
            assertThat(exact.get("nextCursor").isNull()).isTrue();
        }
    }

    @Nested
    @DisplayName("필터")
    class Filters {

        private UUID wantPublic;
        private UUID visitedFriends;
        private UUID unsetPrivate;
        private UUID visitedPrivate;

        @BeforeEach
        void records() {
            wantPublic = insertPlace(id(1), "가고 싶은 카페", "OPERATING");
            row(wantPublic).saved(NOW, null).status("WANT_TO_VISIT").updatedAt(NOW.minusSeconds(1)).insert();
            visitedFriends = insertPlace(id(2), "다녀온 식당", "OPERATING");
            row(visitedFriends).status("VISITED").visibility("CLOSE_FRIENDS").updatedAt(NOW.minusSeconds(2)).insert();
            unsetPrivate = insertPlace(id(3), "메모 카페", "OPERATING");
            row(unsetPrivate).memo("메모").visibility("PRIVATE").updatedAt(NOW.minusSeconds(3)).insert();
            visitedPrivate = insertPlace(id(4), "다녀온 카페", "OPERATING");
            row(visitedPrivate).saved(NOW, null).status("VISITED").visibility("PRIVATE").updatedAt(NOW.minusSeconds(4)).insert();
        }

        @Test
        @DisplayName("visitStatus는 wantToGo, visited, unset(방문 상태 없음)으로 고른다")
        void visitStatus() throws Exception {
            assertThat(placeIds(get(bearer(me), "view=all&visitStatus=wantToGo"))).containsExactly(wantPublic);
            assertThat(placeIds(get(bearer(me), "view=all&visitStatus=visited"))).containsExactly(visitedFriends, visitedPrivate);
            assertThat(placeIds(get(bearer(me), "view=all&visitStatus=unset"))).containsExactly(unsetPrivate);
        }

        @Test
        @DisplayName("visibility는 public, closeFriends, private로 고른다")
        void visibility() throws Exception {
            assertThat(placeIds(get(bearer(me), "view=all&visibility=public"))).containsExactly(wantPublic);
            assertThat(placeIds(get(bearer(me), "view=all&visibility=closeFriends"))).containsExactly(visitedFriends);
            assertThat(placeIds(get(bearer(me), "view=all&visibility=private"))).containsExactly(unsetPrivate, visitedPrivate);
        }

        @Test
        @DisplayName("view와 필터 여럿을 보내면 모두 만족하는 기록만 준다")
        void combined() throws Exception {
            assertThat(placeIds(get(bearer(me), "view=saved&visitStatus=visited"))).containsExactly(visitedPrivate);
            assertThat(placeIds(get(bearer(me), "view=all&visitStatus=visited&visibility=private"))).containsExactly(visitedPrivate);
            assertThat(placeIds(get(bearer(me), "view=all&visibility=private&q=" + encode("카페")))).containsExactly(unsetPrivate, visitedPrivate);
            assertThat(placeIds(get(bearer(me), "view=recorded&visitStatus=unset&visibility=public"))).isEmpty();
        }

        /** 필터 뒤에 페이지를 나누면 첫 페이지가 비거나 짧아지지 않는다. 맞는 기록 사이에 맞지 않는 기록이 끼어 있다. */
        @Test
        @DisplayName("필터를 적용한 뒤 페이지를 나눠, limit 1로 넘기면 맞는 기록만 한 건씩 나온다")
        void filtersBeforePaging() throws Exception {
            List<Integer> sizes = new ArrayList<>();
            List<UUID> seen = pageThrough("view=all&visibility=private&limit=1", sizes);

            assertThat(sizes).containsExactly(1, 1);
            assertThat(seen).containsExactly(unsetPrivate, visitedPrivate);
        }
    }

    @Nested
    @DisplayName("장소명 검색 q")
    class PlaceName {

        @Test
        @DisplayName("장소 이름에 부분 일치하고 대소문자를 구분하지 않는다")
        void partialAndCaseInsensitive() throws Exception {
            UUID blue = savedPlace(1, "Blue CAFE 성수");
            UUID cafe = savedPlace(2, "성수 cafe");
            savedPlace(3, "Blue Bottle");

            assertThat(placeIds(get(bearer(me), "view=saved&q=Cafe"))).containsExactly(cafe, blue);
            assertThat(placeIds(get(bearer(me), "view=saved&q=" + encode("수 c")))).containsExactly(cafe);
        }

        @Test
        @DisplayName("공백(탭, 줄바꿈 포함)을 위치와 관계없이 지우고 찾으며, 공백만 있거나 빈 값이면 조건 없이 모두 준다")
        void trimsAndIgnoresBlank() throws Exception {
            UUID cafe = savedPlace(1, "성수 카페");
            UUID park = savedPlace(2, "서울숲");

            assertThat(placeIds(get(bearer(me), "view=saved&q=" + encode(" \t카페\n ")))).containsExactly(cafe);
            assertThat(placeIds(get(bearer(me), "view=saved&q=" + encode(" \t ")))).containsExactly(park, cafe);
            assertThat(placeIds(get(bearer(me), "view=saved&q="))).containsExactly(park, cafe);
        }

        @Test
        @DisplayName("검색어와 장소 이름의 띄어쓰기 차이를 무시한다")
        void ignoresSpacing() throws Exception {
            UUID gangnam = savedPlace(1, "공차 강남점");
            UUID hongdae = savedPlace(2, "공 차 홍대점");

            List<UUID> spaced = placeIds(get(bearer(me), "view=saved&q=" + encode("공 차")));
            List<UUID> joined = placeIds(get(bearer(me), "view=saved&q=" + encode("공차")));
            List<UUID> branch = placeIds(get(bearer(me), "view=saved&q=" + encode("공차강남점")));

            assertSoftly(softly -> {
                softly.assertThat(spaced).as("공 차").containsExactly(hongdae, gangnam);
                softly.assertThat(joined).as("공차").containsExactly(hongdae, gangnam);
                softly.assertThat(branch).as("공차강남점").containsExactly(gangnam);
            });
        }

        @Test
        @DisplayName("자모로 나눠 저장한 이름도 띄어쓰기와 관계없이 찾는다")
        void matchesDecomposedName() throws Exception {
            UUID cafe = savedPlace(1, Normalizer.normalize("성수 카페", Normalizer.Form.NFD));

            assertThat(placeIds(get(bearer(me), "view=saved&q=" + encode("성수카페")))).containsExactly(cafe);
        }

        @Test
        @DisplayName("NFD로 보낸 검색어도 NFC로 정규화해 찾는다")
        void normalizesToNfc() throws Exception {
            UUID cafe = savedPlace(1, "성수 카페");
            savedPlace(2, "서울숲");
            String decomposed = Normalizer.normalize("카페", Normalizer.Form.NFD);

            assertThat(decomposed).isNotEqualTo("카페");
            assertThat(placeIds(get(bearer(me), "view=saved&q=" + encode(decomposed)))).containsExactly(cafe);
        }

        @Test
        @DisplayName("%, _, 역슬래시는 글자 그대로 찾는다")
        void escapesLikeCharacters() throws Exception {
            UUID percent = savedPlace(1, "100% 커피");
            savedPlace(2, "1000 커피");
            UUID underscore = savedPlace(3, "a_b 바");
            savedPlace(4, "axb 바");
            UUID backslash = savedPlace(5, "c\\d 식당");
            savedPlace(6, "cd 식당");

            assertThat(placeIds(get(bearer(me), "view=saved&q=" + encode("0%")))).containsExactly(percent);
            assertThat(placeIds(get(bearer(me), "view=saved&q=" + encode("%")))).containsExactly(percent);
            assertThat(placeIds(get(bearer(me), "view=saved&q=" + encode("a_b")))).containsExactly(underscore);
            assertThat(placeIds(get(bearer(me), "view=saved&q=" + encode("c\\d")))).containsExactly(backslash);
        }

        @Test
        @DisplayName("값 하나 안의 쉼표는 글자로 찾는다")
        void commaIsLiteral() throws Exception {
            UUID comma = savedPlace(1, "a,b 카페");
            savedPlace(2, "a 카페");

            assertThat(placeIds(get(bearer(me), "view=saved&q=" + encode("a,b")))).containsExactly(comma);
        }

        private UUID savedPlace(int n, String name) {
            UUID placeId = insertPlace(id(n), name, "OPERATING");
            row(placeId).saved(NOW, null).insert();
            return placeId;
        }
    }

    @Nested
    @DisplayName("커서")
    class Cursor {

        @BeforeEach
        void records() {
            for (int n = 1; n <= 3; n++) {
                UUID placeId = insertPlace(id(n), "카페 " + n, "OPERATING");
                row(placeId).saved(NOW.minusSeconds(n), null).status("VISITED").visibility("PRIVATE").updatedAt(NOW.minusSeconds(n)).insert();
            }
        }

        @Test
        @DisplayName("다른 view에 발급된 커서는 400 INVALID_CURSOR")
        void rejectsCursorOfAnotherView() throws Exception {
            String saved = nextCursor("view=saved&limit=1");

            assertError(get(bearer(me), "view=all&limit=1&cursor=" + saved), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "view=recorded&limit=1&cursor=" + saved), 400, "INVALID_CURSOR");
            assertThat(get(bearer(me), "view=saved&limit=1&cursor=" + saved).statusCode()).isEqualTo(200);
        }

        @Test
        @DisplayName("필터를 더하거나 빼거나 값이 다른 요청에 쓴 커서는 400 INVALID_CURSOR")
        void rejectsCursorOfOtherFilters() throws Exception {
            String visited = nextCursor("view=all&visitStatus=visited&limit=1");
            String privateOnly = nextCursor("view=all&visibility=private&limit=1");
            String cafe = nextCursor("view=all&q=" + encode("카페") + "&limit=1");
            String plain = nextCursor("view=all&limit=1");

            assertError(get(bearer(me), "view=all&limit=1&cursor=" + visited), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "view=all&visitStatus=unset&limit=1&cursor=" + visited), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "view=all&limit=1&cursor=" + privateOnly), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "view=all&visibility=public&limit=1&cursor=" + privateOnly), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "view=all&limit=1&cursor=" + cafe), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "view=all&q=" + encode("카") + "&limit=1&cursor=" + cafe), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "view=all&visitStatus=visited&limit=1&cursor=" + plain), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "view=all&visibility=private&limit=1&cursor=" + plain), 400, "INVALID_CURSOR");
            assertError(get(bearer(me), "view=all&q=" + encode("카페") + "&limit=1&cursor=" + plain), 400, "INVALID_CURSOR");
        }

        @Test
        @DisplayName("같은 조건이면 필터 순서와 검색어 띄어쓰기가 달라도 커서를 받는다")
        void acceptsSameConditions() throws Exception {
            String cursor = nextCursor("view=all&visitStatus=visited&visibility=private&q=" + encode("카페") + "&limit=1");

            HttpResponse<String> res = get(bearer(me), "visibility=private&q=" + encode(" 카 페 ") + "&view=all&visitStatus=visited&limit=1&cursor=" + cursor);

            assertThat(res.statusCode()).isEqualTo(200);
            assertThat(placeIds(res)).containsExactly(id(2));
        }

        @Test
        @DisplayName("조회 조건이 q인 예전 커서는 400 INVALID_CURSOR")
        void rejectsCursorOfOldSearchRule() throws Exception {
            String cursor = nextCursor("view=all&q=" + encode("카페") + "&limit=1");
            String old = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).replace("\"nameKey\"", "\"q\"");
            assertThat(old).contains("\"q\":\"카페\"");

            assertError(get(bearer(me), "view=all&limit=1&q=" + encode("카페") + "&cursor="
                    + Base64.getUrlEncoder().withoutPadding().encodeToString(old.getBytes(StandardCharsets.UTF_8))), 400, "INVALID_CURSOR");
        }

        @Test
        @DisplayName("다른 프로필에 발급된 커서는 같은 계정의 프로필이어도 400 INVALID_CURSOR")
        void rejectsCursorOfAnotherProfile() throws Exception {
            UUID sibling = insertProfile(meAccount, false);
            String cursor = nextCursor("view=saved&limit=1");

            assertError(get(bearer(sibling), "view=saved&limit=1&cursor=" + cursor), 400, "INVALID_CURSOR");
        }

        @Test
        @DisplayName("형식이 잘못된 커서와 다른 목록의 커서는 400 INVALID_CURSOR")
        void rejectsMalformedOrOtherList() throws Exception {
            String notJson = Base64.getUrlEncoder().withoutPadding().encodeToString("hello".getBytes(StandardCharsets.UTF_8));
            String feed = envelope("GET /feed/home", "{}", "{\"activityAt\":\"" + NOW + "\",\"kind\":\"post\",\"id\":\"" + id(1) + "\"}");
            String noPlaceId = envelope("GET /me/place-records", "{\"view\":\"saved\"}", "{\"at\":\"" + NOW + "\"}");

            for (String cursor : List.of("!!!", notJson, "", feed, noPlaceId)) {
                assertError(get(bearer(me), "view=saved&cursor=" + cursor), 400, "INVALID_CURSOR");
            }
        }

        @Test
        @DisplayName("서버가 만든 모양의 커서를 직접 만들어도 같은 조건이면 그 다음부터 준다")
        void acceptsHandMadeCursorOfSameScope() throws Exception {
            String cursor = envelope("GET /me/place-records", "{\"view\":\"saved\"}",
                    "{\"at\":\"" + NOW.minusSeconds(1) + "\",\"placeId\":\"" + id(1) + "\"}");

            assertThat(placeIds(get(bearer(me), "view=saved&cursor=" + cursor))).containsExactly(id(2), id(3));
        }

        private String nextCursor(String query) throws Exception {
            JsonNode next = json.readTree(get(bearer(me), query).body()).get("nextCursor");
            assertThat(next.isNull()).as("다음 커서").isFalse();
            return next.asString();
        }
    }

    @Test
    @DisplayName("폐업 장소도 목록에 남고 businessStatus는 closed다")
    void keepsClosedPlace() throws Exception {
        UUID closed = insertPlace("폐업한 곳", "CLOSED");
        row(closed).saved(NOW, null).memo("추억").insert();

        JsonNode items = json.readTree(get(bearer(me), "view=all").body()).get("items");

        assertThat(items.size()).isEqualTo(1);
        assertThat(items.get(0).get("place").get("businessStatus").asString()).isEqualTo("closed");
    }

    @Test
    @DisplayName("다른 프로필(같은 계정의 다른 프로필 포함)의 기록은 섞이지 않는다")
    void onlyMyRecords() throws Exception {
        UUID shared = insertPlace(id(1), "같은 장소", "OPERATING");
        UUID othersOnly = insertPlace(id(2), "남의 장소", "OPERATING");
        UUID siblingOnly = insertPlace(id(3), "다른 내 프로필 장소", "OPERATING");
        UUID other = insertProfile(insertAccount(), true);
        UUID sibling = insertProfile(meAccount, false);
        row(shared).saved(NOW, null).memo("내 메모").insert();
        row(shared).profile(other).saved(NOW, null).memo("남의 메모").status("VISITED").insert();
        row(othersOnly).profile(other).saved(NOW, null).insert();
        row(siblingOnly).profile(sibling).saved(NOW, null).memo("다른 프로필 메모").insert();

        JsonNode items = json.readTree(get(bearer(me), "view=all").body()).get("items");

        assertThat(items.size()).isEqualTo(1);
        assertThat(items.get(0).get("record").get("memo").asString()).isEqualTo("내 메모");
        assertThat(items.get(0).get("record").get("visitStatus").isNull()).isTrue();
        assertThat(placeIds(get(bearer(sibling), "view=all"))).containsExactly(siblingOnly);
    }

    @Test
    @DisplayName("나만 보기 기록과 노출 제한 중인 리뷰도 본인에게는 내용과 함께 보이고, 리뷰의 restricted는 진행 중인 제한만 참이다")
    void ownerSeesPrivateAndRestricted() throws Exception {
        UUID restricted = insertPlace(id(1), "제한 리뷰", "OPERATING");
        UUID ended = insertPlace(id(2), "제한 끝난 리뷰", "OPERATING");
        UUID restrictedReview = UUID.randomUUID();
        UUID endedReview = UUID.randomUUID();
        row(restricted).visibility("PRIVATE").review(restrictedReview).updatedAt(NOW).insert();
        row(ended).visibility("PRIVATE").review(endedReview).updatedAt(NOW.minusSeconds(1)).insert();
        restrict("REPRESENTATIVE_REVIEW", restrictedReview, null);
        restrict("REPRESENTATIVE_REVIEW", endedReview, NOW.minus(Duration.ofDays(1)));
        restrict("PROFILE", me, null);

        JsonNode items = json.readTree(get(bearer(me), "view=recorded").body()).get("items");

        assertThat(items.size()).isEqualTo(2);
        JsonNode first = items.get(0).get("record");
        assertThat(first.get("visibility").asString()).isEqualTo("private");
        assertThat(first.get("representativeReview").get("id").asString()).isEqualTo(restrictedReview.toString());
        assertThat(first.get("representativeReview").get("text").asString()).isEqualTo("리뷰");
        assertThat(first.get("representativeReview").get("restricted").asBoolean()).isTrue();
        assertThat(items.get(1).get("record").get("representativeReview").get("restricted").asBoolean()).isFalse();
    }

    @Nested
    @DisplayName("요청 오류")
    class Errors {

        @Test
        @DisplayName("view가 없거나 정한 값이 아니면(대소문자, 빈 값, 여러 번 포함) 400 VALIDATION_FAILED")
        void rejectsInvalidView() throws Exception {
            for (String query : List.of("", "view=", "view=SAVED", "view=mine", "view=saved&view=all", "visitStatus=visited")) {
                assertError(get(bearer(me), query), 400, "VALIDATION_FAILED");
            }
        }

        @Test
        @DisplayName("visitStatus, visibility가 정한 값이 아니면 400 VALIDATION_FAILED")
        void rejectsInvalidFilters() throws Exception {
            for (String query : List.of("visitStatus=", "visitStatus=none", "visitStatus=NONE", "visitStatus=Visited", "visitStatus=wantToVisit",
                    "visitStatus=visited&visitStatus=unset", "visibility=", "visibility=PRIVATE", "visibility=friends",
                    "visibility=public&visibility=private")) {
                assertError(get(bearer(me), "view=all&" + query), 400, "VALIDATION_FAILED");
            }
        }

        /**
         * 널 문자는 공백 제거와 NFC를 그대로 통과하지만 PostgreSQL text 값에 넣을 수 없어 쿼리 실행에서 500이 났다(PR #59 리뷰).
         * 공백 사이에 있어도 지워지지 않는다.
         */
        @Test
        @DisplayName("q에 널 문자가 있으면 위치와 관계없이 400 VALIDATION_FAILED")
        void rejectsNulInQ() throws Exception {
            row(insertPlace("성수 카페", "OPERATING")).saved(NOW, null).insert();

            for (String q : List.of("%00", "a%00", "%00b", "%E1%84%8E%00%E1%85%A1", "%20%00%20")) {
                assertError(get(bearer(me), "view=all&q=" + q), 400, "VALIDATION_FAILED");
            }
        }

        @Test
        @DisplayName("q를 여러 번 보내면 400 VALIDATION_FAILED")
        void rejectsRepeatedQ() throws Exception {
            assertError(get(bearer(me), "view=all&q=a&q=b"), 400, "VALIDATION_FAILED");
            assertError(get(bearer(me), "view=all&q=a&q=a"), 400, "VALIDATION_FAILED");
        }

        /** 같은 값을 두 번 보내도 거절한다. 값이 하나뿐이면 통과하는 요청이라 중복 자체가 이유임을 드러낸다(places-and-records "내 장소 기록 목록 조회"). */
        @Test
        @DisplayName("view, visitStatus, visibility를 같은 값으로 여러 번 보내도 400 VALIDATION_FAILED")
        void rejectsRepeatedConditions() throws Exception {
            for (String query : List.of("view=all&view=all", "view=all&visitStatus=visited&visitStatus=visited",
                    "view=all&visibility=private&visibility=private")) {
                assertError(get(bearer(me), query), 400, "VALIDATION_FAILED");
            }
        }

        @Test
        @DisplayName("limit을 여러 번 보내면 같은 유효한 값이어도 400 VALIDATION_FAILED")
        void rejectsRepeatedLimit() throws Exception {
            assertError(get(bearer(me), "view=all&limit=1&limit=1"), 400, "VALIDATION_FAILED");
            assertError(get(bearer(me), "view=all&limit=1&limit=2"), 400, "VALIDATION_FAILED");
        }

        /** 한 번만 보내면 통과하는 커서를 두 번 보낸다. 디코딩 전에 막아야 INVALID_CURSOR가 아니라 VALIDATION_FAILED다(PR #59 리뷰). */
        @Test
        @DisplayName("cursor를 여러 번 보내면 유효한 커서여도 디코딩 전에 400 VALIDATION_FAILED")
        void rejectsRepeatedCursor() throws Exception {
            for (int i = 0; i < 2; i++) {
                row(insertPlace("P" + i, "OPERATING")).saved(NOW.minusSeconds(i), null).insert();
            }
            String cursor = json.readTree(get(bearer(me), "view=saved&limit=1").body()).get("nextCursor").asString();

            assertThat(get(bearer(me), "view=saved&limit=1&cursor=" + cursor).statusCode()).isEqualTo(200);
            assertError(get(bearer(me), "view=saved&limit=1&cursor=" + cursor + "&cursor=" + cursor), 400, "VALIDATION_FAILED");
            assertError(get(bearer(me), "view=saved&limit=1&cursor=" + cursor + "&cursor=!!!"), 400, "VALIDATION_FAILED");
        }

        @Test
        @DisplayName("검사 순서는 limit, 조회 조건, cursor다. 앞의 것이 어긋나면 뒤의 cursor 오류는 나오지 않는다")
        void checksInDocumentedOrder() throws Exception {
            assertError(get(bearer(me), "view=all&limit=1&limit=1&cursor=!!!"), 400, "VALIDATION_FAILED");
            assertError(get(bearer(me), "view=all&view=all&cursor=!!!"), 400, "VALIDATION_FAILED");
            assertError(get(bearer(me), "view=all&cursor=!!!&cursor=!!!"), 400, "VALIDATION_FAILED");
            assertError(get(bearer(me), "view=all&cursor=!!!"), 400, "INVALID_CURSOR");
        }

        @Test
        @DisplayName("토큰이 없으면 쿼리를 여러 번 보내도 401 AUTHENTICATION_REQUIRED")
        void tokenBeforeRepeatedQueries() throws Exception {
            assertError(get(null, "view=all&view=all&limit=1&limit=1&cursor=a&cursor=b"), 401, "AUTHENTICATION_REQUIRED");
        }

        @Test
        @DisplayName("limit이 0, 101, 정수가 아니거나 비어 있으면 400 VALIDATION_FAILED")
        void rejectsInvalidLimit() throws Exception {
            for (String query : List.of("limit=0", "limit=101", "limit=abc", "limit=1.5", "limit=")) {
                assertError(get(bearer(me), "view=all&" + query), 400, "VALIDATION_FAILED");
            }
        }

        @Test
        @DisplayName("조건 오류를 커서 오류보다 먼저 본다")
        void conditionErrorBeforeCursor() throws Exception {
            assertError(get(bearer(me), "view=bad&cursor=!!!"), 400, "VALIDATION_FAILED");
            assertError(get(bearer(me), "view=all&limit=0&cursor=!!!"), 400, "VALIDATION_FAILED");
        }

        @Test
        @DisplayName("토큰이 없으면 조건이 잘못돼도 401 AUTHENTICATION_REQUIRED")
        void requiresToken() throws Exception {
            assertError(get(null, "view=all"), 401, "AUTHENTICATION_REQUIRED");
            assertError(get(null, "view=bad"), 401, "AUTHENTICATION_REQUIRED");
        }

        @Test
        @DisplayName("삭제된 프로필의 토큰이면 409 PROFILE_UNAVAILABLE")
        void rejectsDeletedProfile() throws Exception {
            UUID deleted = insertProfile(meAccount, false);
            jdbc.update("UPDATE profiles SET status = 'DELETED', username = NULL, visibility = NULL, deleted_at = ? WHERE id = ?", ts(NOW), deleted);

            assertError(get(bearer(deleted), "view=all"), 409, "PROFILE_UNAVAILABLE");
        }
    }

    private List<UUID> pageThrough(String query, List<Integer> sizes) throws Exception {
        List<UUID> seen = new ArrayList<>();
        String cursor = null;
        do {
            HttpResponse<String> res = get(bearer(me), query + (cursor == null ? "" : "&cursor=" + cursor));
            assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
            JsonNode body = json.readTree(res.body());
            sizes.add(body.get("items").size());
            seen.addAll(placeIds(body.get("items")));
            cursor = body.get("nextCursor").isNull() ? null : body.get("nextCursor").asString();
        } while (cursor != null && sizes.size() < 10);
        return seen;
    }

    private List<UUID> placeIds(HttpResponse<String> res) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        return placeIds(json.readTree(res.body()).get("items"));
    }

    /** place.id와 record.placeId가 같은지도 함께 본다. */
    private static List<UUID> placeIds(JsonNode items) {
        List<UUID> ids = new ArrayList<>();
        items.forEach(item -> {
            assertThat(item.get("record").get("placeId").asString()).isEqualTo(item.get("place").get("id").asString());
            ids.add(UUID.fromString(item.get("place").get("id").asString()));
        });
        return ids;
    }

    private static UUID id(int n) {
        return UUID.fromString("00000000-0000-7000-8000-%012d".formatted(n));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** 내 프로필에 발급된 것처럼 만든 커서 */
    private String envelope(String route, String conditions, String key) {
        String envelope = "{\"v\":1,\"r\":\"" + route + "\",\"c\":" + conditions + ",\"p\":\"" + me + "\",\"k\":" + key + "}";
        return Base64.getUrlEncoder().withoutPadding().encodeToString(envelope.getBytes(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> get(String authorization, String query) throws Exception {
        String uri = "http://localhost:" + port + RECORDS + (query.isEmpty() ? "" : "?" + query);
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

    private RecordRow row(UUID placeId) {
        return new RecordRow(placeId);
    }

    /** profile_places 한 행. 기본값: 내 프로필, 미저장, 메모 없음, 방문 상태 NONE, 전체 공개, 리뷰 없음, 수정 시각 NOW */
    private final class RecordRow {

        private final UUID placeId;
        private UUID profile = me;
        private Instant savedAt;
        private String icon;
        private String memo;
        private String status = "NONE";
        private String visibility = "PUBLIC";
        private UUID reviewId;
        private Instant updatedAt = NOW;

        RecordRow(UUID placeId) {
            this.placeId = placeId;
        }

        RecordRow profile(UUID value) {
            profile = value;
            return this;
        }

        RecordRow saved(Instant at, String iconCode) {
            savedAt = at;
            icon = iconCode;
            return this;
        }

        RecordRow memo(String value) {
            memo = value;
            return this;
        }

        RecordRow status(String value) {
            status = value;
            return this;
        }

        RecordRow visibility(String value) {
            visibility = value;
            return this;
        }

        /** 별점 5, 본문 "리뷰", 버전 1, 최초 작성 이틀 전, 마지막 변경 하루 전 */
        RecordRow review(UUID id) {
            reviewId = id;
            return this;
        }

        RecordRow updatedAt(Instant value) {
            updatedAt = value;
            return this;
        }

        /** @return profile_places.id */
        UUID insert() {
            UUID id = UUID.randomUUID();
            boolean reviewed = reviewId != null;
            jdbc.update("INSERT INTO profile_places (id, profile_id, place_id, saved_at, saved_icon_code, memo, status, visibility, review_id, "
                            + "review_version, rating, review, review_created_at, review_updated_at, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id, profile, placeId, savedAt == null ? null : ts(savedAt), icon, memo, status, visibility, reviewId,
                    reviewed ? 1L : null, reviewed ? new BigDecimal("5") : null, reviewed ? "리뷰" : null,
                    reviewed ? ts(NOW.minus(Duration.ofDays(2))) : null, reviewed ? ts(NOW.minus(Duration.ofDays(1))) : null,
                    ts(NOW.minus(Duration.ofDays(3))), ts(updatedAt));
            return id;
        }
    }

    private UUID insertAccount() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                id, id + "@example.com", ts(NOW), ts(NOW), ts(NOW));
        return id;
    }

    private UUID insertProfile(UUID account, boolean isDefault) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', ?, ?, 'PUBLIC', ?, ?)", id, account, isDefault, "u" + id.toString().substring(24), ts(NOW), ts(NOW));
        return id;
    }

    private UUID insertPlace(String name, String businessStatus) {
        return insertPlace(UUID.randomUUID(), name, businessStatus);
    }

    /** 장소와 카테고리는 관리자 백엔드가 쓰는 테이블이라 회원 계정은 읽기만 한다. 스키마 소유 계정으로 넣는다. */
    private UUID insertPlace(UUID id, String name, String businessStatus) {
        boolean verified = !businessStatus.equals("OPERATING");
        owner.update("INSERT INTO places (id, name, business_status, business_status_source, business_status_verified_at, latitude, longitude, "
                        + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, 37.5, 127.0, ?, ?)",
                id, name, businessStatus, verified ? "테스트" : null, verified ? ts(NOW) : null, ts(NOW), ts(NOW));
        owner.update("INSERT INTO place_category_assignments (place_id, category_id, is_primary) VALUES (?, ?, true)", id, category);
        return id;
    }

    private UUID insertMedia(UUID ownerProfile) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO media (id, owner_profile_id, storage_key, content_type, size_bytes, status, upload_expires_at, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'image/webp', 1024, 'READY', ?, ?, ?)", id, ownerProfile, "media/" + id, ts(NOW), ts(NOW), ts(NOW));
        return id;
    }

    /**
     * 노출 제한은 관리자 백엔드가 쓰는 테이블이라 스키마 소유 계정으로 넣는다.
     *
     * @param targetType PROFILE, REPRESENTATIVE_REVIEW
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
        jdbc.update("DELETE FROM profile_place_photos");
        jdbc.update("DELETE FROM profile_places");
        owner.update("DELETE FROM place_photos");
        owner.update("DELETE FROM place_category_assignments");
        owner.update("DELETE FROM place_categories");
        owner.update("DELETE FROM places");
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
