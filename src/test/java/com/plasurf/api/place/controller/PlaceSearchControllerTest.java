package com.plasurf.api.place.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.place.entity.PlaceNameTerm;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 장소 검색 API를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/places-and-records.md "장소 검색", "장소명 비교", "장소 응답 형식", design/api/openapi/member/places.yaml searchPlaces,
 *       design/api/README.md "페이지 조회"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("장소 검색 API")
class PlaceSearchControllerTest {

    /** 유니코드 White_Space 25자(design/api/places-and-records.md "장소명 비교"). 구현과 따로 적어 구현이 지우는 범위를 확인한다. */
    private static final List<Integer> WHITE_SPACE = List.of(0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0x85, 0xA0, 0x1680, 0x2000, 0x2001,
            0x2002, 0x2003, 0x2004, 0x2005, 0x2006, 0x2007, 0x2008, 0x2009, 0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000);

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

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
        places.clear(social);
    }

    @Test
    @DisplayName("이름 부분 일치는 대소문자와 띄어쓰기를 무시한다. %, _, 역슬래시는 글자 그대로 찾는다")
    void namesMatchLiterally() throws Exception {
        places.place("Blue Bottle");
        places.place("BlueBottle");
        places.place("100% 커피");
        places.place("100점 커피");
        places.place("a_b");
        places.place("axb");
        places.place("back\\slash");

        assertThat(names(null, "q=" + enc("  blue b  "))).containsExactly("Blue Bottle", "BlueBottle");
        assertThat(names(null, "q=" + enc("0%"))).containsExactly("100% 커피");
        assertThat(names(null, "q=" + enc("_"))).containsExactly("a_b");
        assertThat(names(null, "q=" + enc("\\"))).containsExactly("back\\slash");
    }

    /** 나가나에는 가나가의 한 글자, 두 글자 조각이 모두 있다. 조각은 후보만 좁히므로 이어진 글자인지 다시 확인해야 한다. */
    @Test
    @DisplayName("조각이 모두 있어도 검색어가 이어서 들어 있지 않은 이름은 찾지 않는다")
    void requiresContiguousMatch() throws Exception {
        places.place("나가나");
        places.place("가 나가");

        assertThat(names(null, "q=" + enc("가나가"))).containsExactly("가 나가");
    }

    @Test
    @DisplayName("검색어와 장소 이름의 띄어쓰기 차이를 무시한다")
    void ignoresSpacing() throws Exception {
        places.place("공차 강남점");
        places.place("공 차 홍대점");

        List<String> spaced = names(null, "q=" + enc("공 차"));
        List<String> joined = names(null, "q=" + enc("공차"));
        List<String> branch = names(null, "q=" + enc("공차강남점"));

        assertSoftly(softly -> {
            softly.assertThat(spaced).as("공 차").containsExactlyInAnyOrder("공 차 홍대점", "공차 강남점");
            softly.assertThat(joined).as("공차").containsExactlyInAnyOrder("공 차 홍대점", "공차 강남점");
            softly.assertThat(branch).as("공차강남점").containsExactly("공차 강남점");
        });
    }

    @Test
    @DisplayName("White_Space 25자는 검색어와 장소 이름 어느 쪽에 있어도 지우고 찾는다. White_Space가 아닌 제어 문자는 남긴다")
    void ignoresEveryWhiteSpaceOnBothSides() throws Exception {
        assertThat(WHITE_SPACE).hasSize(25);
        for (int space : WHITE_SPACE) {
            places.place("가" + Character.toString(space) + "나");
        }
        places.place("가" + Character.toString(0x1C) + "나");

        assertThat(names(null, "limit=100&q=" + enc("가나"))).hasSize(25);
        for (int space : WHITE_SPACE) {
            assertThat(names(null, "limit=100&q=" + enc("가" + Character.toString(space) + "나")))
                    .as("U+%04X", space).hasSize(25);
        }
    }

    /** 검색어는 자바가, 장소 이름은 DB 함수가 정리한다. 지우는 문자가 하나라도 다르면 찾지 못하는 이름이 생긴다. */
    @Test
    @DisplayName("모든 코드 포인트에서 검색어 정리와 place_search_name가 지우는 문자가 같다")
    void javaAndDatabaseRemoveSameCharacters() {
        List<Integer> java = IntStream.rangeClosed(1, Character.MAX_CODE_POINT)
                .filter(codePoint -> codePoint < Character.MIN_SURROGATE || codePoint > Character.MAX_SURROGATE)
                .filter(codePoint -> PlaceNameTerm.of(Character.toString(codePoint)) == null)
                .boxed().toList();
        List<Integer> database = jdbc.queryForList("SELECT cp FROM generate_series(1, ?) AS cp WHERE cp NOT BETWEEN ? AND ? "
                + "AND place_search_name(chr(cp)) = '' ORDER BY cp", Integer.class,
                Character.MAX_CODE_POINT, (int) Character.MIN_SURROGATE, (int) Character.MAX_SURROGATE);

        assertThat(java).containsExactlyElementsOf(WHITE_SPACE);
        assertThat(database).containsExactlyElementsOf(WHITE_SPACE);
    }

    @Test
    @DisplayName("자모로 나눠 저장한 이름도 찾고 응답의 이름은 저장한 표기 그대로다")
    void matchesDecomposedName() throws Exception {
        String decomposed = Normalizer.normalize("성수 카페", Normalizer.Form.NFD);
        places.place(decomposed);

        assertThat(decomposed).isNotEqualTo("성수 카페");
        assertThat(names(null, "q=" + enc("성수카페"))).containsExactly(decomposed);
        assertThat(names(null, "q=" + enc("수 카"))).containsExactly(decomposed);
    }

    @Test
    @DisplayName("띄어쓰기를 무시해도 %, _, 역슬래시는 글자 그대로이고 대소문자를 무시한다")
    void matchesSpecialCharactersAcrossSpaces() throws Exception {
        places.place("100 % 커피");
        places.place("100 점 커피");
        places.place("a _ b");
        places.place("a x b");
        places.place("back \\ slash");
        places.place("Blue Bottle");

        assertThat(names(null, "q=" + enc("0%"))).containsExactly("100 % 커피");
        assertThat(names(null, "q=" + enc("a_b"))).containsExactly("a _ b");
        assertThat(names(null, "q=" + enc("k\\s"))).containsExactly("back \\ slash");
        assertThat(names(null, "q=" + enc("EBO"))).containsExactly("Blue Bottle");
    }

    /** 같음, 시작, 나머지 묶음은 공백을 지운 이름으로 나누고, 묶음 안은 저장된 이름의 코드 포인트 순서다(공백이 글자보다 앞이다). */
    @Test
    @DisplayName("띄어쓰기만 다른 검색어는 결과와 순서가 같고 어느 페이지 크기에서도 빠지거나 겹치지 않는다")
    void sameOrderRegardlessOfSpacing() throws Exception {
        List<String> expected = new ArrayList<>();
        expected.addAll(placesInIdOrder("공 차", 2));
        expected.addAll(placesInIdOrder("공차", 1));
        expected.addAll(placesInIdOrder("공 차 홍대점", 1));
        expected.addAll(placesInIdOrder("공차 강남점", 2));
        expected.addAll(placesInIdOrder("새 공 차", 1));
        expected.addAll(placesInIdOrder("새 공차", 2));
        places.place("공 항 차");
        UUID viewer = social.member();

        for (String q : List.of("공차", "공 차")) {
            for (int limit = 1; limit <= 5; limit++) {
                assertThat(social.allItems(viewer, "/places?q=" + enc(q), limit)).extracting(item -> item.get("id").asString())
                        .as(q + ", limit " + limit).containsExactlyElementsOf(expected);
            }
        }
    }

    @Test
    @DisplayName("띄어쓰기만 다른 검색어에 커서를 이어 쓸 수 있고, 조회 조건이 q인 예전 커서는 400 INVALID_CURSOR다")
    void cursorOfSpacedAndOldSearch() throws Exception {
        places.place("공차 1");
        places.place("공 차 2");
        String cursor = social.body(social.send("GET", "/places?limit=1&q=" + enc("공차"), null, null)).get("nextCursor").asString();
        String json = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        String old = json.replace("\"nameKey\"", "\"q\"");
        assertThat(old).contains("\"q\":\"공차\"");

        assertThat(names(null, "limit=1&q=" + enc("공 차") + "&cursor=" + cursor)).containsExactly("공차 1");
        social.assertError(social.send("GET", "/places?limit=1&q=" + enc("공차") + "&cursor="
                + Base64.getUrlEncoder().withoutPadding().encodeToString(old.getBytes(StandardCharsets.UTF_8)), null, null),
                400, "INVALID_CURSOR");
    }

    /** 검색어 없이 받은 커서의 조회 조건은 예전과 같아, 배포 전에 받은 커서도 계속 쓴다. */
    @Test
    @DisplayName("카테고리만으로 받은 커서의 조회 조건은 categoryCode뿐이고 이어서 읽는다")
    void cursorWithoutSearchTermIsUnchanged() throws Exception {
        UUID category = places.category("dessert", "디저트", "cake", 0, true);
        for (String name : List.of("가", "나")) {
            places.assignCategory(places.place(name), category, false);
        }

        String cursor = get(null, "categoryCode=dessert&limit=1").get("nextCursor").asString();

        assertThat(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8))
                .contains("\"c\":{\"categoryCode\":\"dessert\"}");
        assertThat(names(null, "categoryCode=dessert&limit=1&cursor=" + cursor)).containsExactly("나");
    }

    @Test
    @DisplayName("한 글자 검색어와 대소문자가 다른 검색어로 찾는다")
    void oneLetterAndOtherCase() throws Exception {
        places.place("성수 커피");
        places.place("Bakery");

        assertThat(names(null, "q=" + enc("커"))).containsExactly("성수 커피");
        assertThat(names(null, "q=b")).containsExactly("Bakery");
        assertThat(names(null, "q=bAKERY")).containsExactly("Bakery");
    }

    /**
     * 같은 이름 → 검색어로 시작 → 나머지. 묶음 안은 코드 포인트 순서라 대문자가 소문자보다 앞이다(DB 기본 정렬 규칙과 다르다).
     * 같은 이름 셋과 묶음이 바뀌는 자리를 모든 페이지 크기의 경계에 건다.
     */
    @Test
    @DisplayName("묶음, 이름 코드 포인트, 장소 ID 순서이고 어느 페이지 크기에서도 빠지거나 겹치지 않는다")
    void sortedAndPaged() throws Exception {
        List<UUID> exact = new ArrayList<>(List.of(places.place("Cafe"), places.place("Cafe")));
        exact.sort((a, b) -> a.toString().compareTo(b.toString()));
        UUID lowerExact = places.place("cafe");
        UUID prefixUpper = places.place("Cafe Z");
        UUID prefixLower = places.place("cafe a");
        List<UUID> restSame = new ArrayList<>(List.of(places.place("A cafe"), places.place("A cafe"), places.place("A cafe")));
        restSame.sort((a, b) -> a.toString().compareTo(b.toString()));
        UUID restLower = places.place("a cafe");
        List<String> expected = new ArrayList<>();
        exact.forEach(id -> expected.add(id.toString()));
        expected.addAll(List.of(lowerExact.toString(), prefixUpper.toString(), prefixLower.toString()));
        restSame.forEach(id -> expected.add(id.toString()));
        expected.add(restLower.toString());
        UUID viewer = social.member();

        for (int limit = 1; limit <= 4; limit++) {
            assertThat(social.allItems(viewer, "/places?q=cafe", limit)).extracting(item -> item.get("id").asString())
                    .as("limit " + limit).containsExactlyElementsOf(expected);
        }
    }

    @Test
    @DisplayName("카테고리만 보내면 이름, ID 순서다. 대표가 아닌 카테고리로도 찾고, 폐업은 빼고 휴업은 넣는다")
    void categoryAndBusinessStatus() throws Exception {
        UUID category = places.category("dessert", "디저트", "cake", 0, true);
        for (UUID place : List.of(places.place("나"), places.place("가", "TEMPORARILY_CLOSED"), places.place("다", "CLOSED"))) {
            places.assignCategory(place, category, false);
        }
        places.place("라");

        assertThat(names(null, "categoryCode=dessert")).containsExactly("가", "나");
        assertThat(names(null, "categoryCode=dessert&q=" + enc("나"))).containsExactly("나");
        assertThat(names(null, "categoryCode=dessert&q=" + enc(Character.toString(0xA0) + Character.toString(0x3000))))
                .containsExactly("가", "나");
        assertThat(names(null, "categoryCode=none")).isEmpty();
        assertThat(names(null, "categoryCode=")).isEmpty();
        assertThat(names(null, "categoryCode=%00")).isEmpty();
        assertThat(get(null, "categoryCode=dessert").get("items").get(0).get("businessStatus").asString()).isEqualTo("temporarilyClosed");
    }

    @Test
    @DisplayName("비회원은 viewer가 null이고 회원은 저장 표시를 받는다. 200은 캐시하지 않는다")
    void viewerByMembership() throws Exception {
        UUID place = places.place("서점");
        places.photo(place, 1, "place/a.webp");
        UUID me = social.member();
        places.record(me, place).saved(FixedTestClock.NOW, "star").insert();

        HttpResponse<String> anonymous = social.send("GET", "/places?q=" + enc("서점"), null, null);
        JsonNode item = social.body(anonymous).get("items").get(0);

        social.assertNoStore(anonymous);
        assertThat(social.body(anonymous).propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "name", "roadAddress", "lotAddress", "region", "position",
                "primaryCategory", "businessStatus", "photo", "viewer");
        assertThat(item.get("viewer").isNull()).isTrue();
        JsonNode viewer = get(me, "q=" + enc("서점")).get("items").get(0).get("viewer");
        assertThat(viewer.get("savedByMe").asBoolean()).isTrue();
        assertThat(viewer.get("savedProfileCount").asLong()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "q=%20%20", "q=%C2%A0%E3%80%80", "q=%09%0A", "q=%00", "q=a&q=b", "categoryCode=a&categoryCode=b", "q=a&limit=0", "q=a&limit=101",
        "q=a&cursor=x&cursor=y"})
    @DisplayName("조건이 없거나 잘못되면 400 VALIDATION_FAILED다")
    void invalidRequests(String query) throws Exception {
        social.assertError(social.send("GET", "/places?" + query, null, null), 400, "VALIDATION_FAILED");
    }

    @Test
    @DisplayName("토큰을 보냈으면 다른 오류보다 먼저 검증한다")
    void badTokenFirst() throws Exception {
        social.assertError(social.send("GET", "/places?limit=0", "Bearer broken", null), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    @DisplayName("다른 조건이나 접근 주체에 발급된 커서, 이름에 널 문자를 넣은 커서는 400 INVALID_CURSOR다")
    void cursorScope() throws Exception {
        places.place("cafe 1");
        places.place("cafe 2");
        String cursor = social.body(social.send("GET", "/places?q=cafe&limit=1", null, null)).get("nextCursor").asString();
        String member = social.bearer(social.member());

        social.assertError(social.send("GET", "/places?q=cafe&cursor=" + cursor, member, null), 400, "INVALID_CURSOR");
        social.assertError(social.send("GET", "/places?q=caf&cursor=" + cursor, null, null), 400, "INVALID_CURSOR");
        social.assertError(social.send("GET", "/places?q=cafe&categoryCode=x&cursor=" + cursor, null, null), 400, "INVALID_CURSOR");
        String json = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        String tampered = json.replace("cafe 1", "cafe" + "\\" + "u0000");
        assertThat(tampered).isNotEqualTo(json);
        social.assertError(social.send("GET", "/places?q=cafe&cursor="
                + Base64.getUrlEncoder().withoutPadding().encodeToString(tampered.getBytes(StandardCharsets.UTF_8)), null, null),
                400, "INVALID_CURSOR");
    }

    /** 같은 이름의 장소를 만들고 장소 ID 순서로 돌려준다. */
    private List<String> placesInIdOrder(String name, int count) {
        return Stream.generate(() -> places.place(name).toString()).limit(count).sorted().toList();
    }

    private JsonNode get(UUID viewer, String query) throws Exception {
        HttpResponse<String> res = social.send("GET", "/places?" + query, viewer == null ? null : social.bearer(viewer), null);
        assertThat(res.statusCode()).isEqualTo(200);
        return social.body(res);
    }

    private List<String> names(UUID viewer, String query) throws Exception {
        return get(viewer, query).get("items").valueStream().map(item -> item.get("name").asString()).toList();
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
