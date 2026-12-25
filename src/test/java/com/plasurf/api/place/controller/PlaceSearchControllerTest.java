package com.plasurf.api.place.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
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
 * 기준: plasurf-docs design/api/places-and-records.md "장소 검색", "장소 응답 형식", design/api/openapi/member/places.yaml searchPlaces,
 *       design/api/README.md "페이지 조회"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("장소 검색 API")
class PlaceSearchControllerTest {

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
    @DisplayName("이름 부분 일치는 대소문자를 무시하고 띄어쓰기는 구분한다. %, _, 역슬래시는 글자 그대로 찾고 검색어의 앞뒤 공백은 지운다")
    void namesMatchLiterally() throws Exception {
        places.place("Blue Bottle");
        places.place("BlueBottle");
        places.place("100% 커피");
        places.place("100점 커피");
        places.place("a_b");
        places.place("axb");
        places.place("back\\slash");

        assertThat(names(null, "q=" + enc("  blue b  "))).containsExactly("Blue Bottle");
        assertThat(names(null, "q=" + enc("0%"))).containsExactly("100% 커피");
        assertThat(names(null, "q=" + enc("_"))).containsExactly("a_b");
        assertThat(names(null, "q=" + enc("\\"))).containsExactly("back\\slash");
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
    @ValueSource(strings = {"", "q=%20%20", "q=%00", "q=a&q=b", "categoryCode=a&categoryCode=b", "q=a&limit=0", "q=a&limit=101",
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
