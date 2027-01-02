package com.plasurf.api.place.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.net.URLEncoder;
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
 * 지도 안의 장소 조회 API를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/places-and-records.md "지도 안의 장소 조회", "장소 응답 형식",
 *       design/api/openapi/member/places.yaml listMapPlaces, policies/product-policy.md "콘텐츠와 프로필의 공개 범위"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("지도 안의 장소 조회 API")
class PlaceMapControllerTest {

    private static final String AREA = "south=37&west=126&north=38&east=128";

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
    @DisplayName("경계 위의 장소를 넣고 밖은 뺀다. 폐업은 빼고 휴업은 넣는다. 이름과 카테고리로 좁힌다")
    void boundsAndConditions() throws Exception {
        at("남서", 37, 126);
        at("북동", 38, 128);
        at("남쪽 밖", 36.999, 127);
        at("북쪽 밖", 38.001, 127);
        at("서쪽 밖", 37.5, 125.999);
        at("동쪽 밖", 37.5, 128.001);
        places.place("폐업", "CLOSED");
        UUID closedTemporarily = places.place("휴업", "TEMPORARILY_CLOSED");
        places.assignCategory(closedTemporarily, places.category("dessert", "디저트", "cake", 0, true), false);

        assertThat(names(null, AREA)).containsExactlyInAnyOrder("남서", "북동", "휴업");
        assertThat(names(null, AREA + "&categoryCode=dessert")).containsExactly("휴업");
        assertThat(names(null, AREA + "&q=%EB%82%A8")).containsExactly("남서");
        assertThat(names(null, AREA + "&q=%20&categoryCode=none")).isEmpty();
        JsonNode body = get(null, AREA);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("items", "truncated");
        assertThat(body.get("items").get(0).get("viewer").isNull()).isTrue();
    }

    @Test
    @DisplayName("이름의 %, _, 역슬래시는 글자 그대로 찾는다")
    void namesMatchLiterally() throws Exception {
        places.place("100% 커피");
        places.place("100점 커피");
        places.place("a_b");
        places.place("axb");
        places.place("back\\slash");

        assertThat(names(null, AREA + "&q=0%25")).containsExactly("100% 커피");
        assertThat(names(null, AREA + "&q=_")).containsExactly("a_b");
        assertThat(names(null, AREA + "&q=%5C")).containsExactly("back\\slash");
    }

    /** 나가나에는 가나가의 한 글자, 두 글자 조각이 모두 있다. 조각은 후보만 좁히므로 이어진 글자인지 다시 확인해야 한다. */
    @Test
    @DisplayName("조각이 모두 있어도 검색어가 이어서 들어 있지 않은 이름은 찾지 않는다")
    void requiresContiguousMatch() throws Exception {
        places.place("나가나");
        places.place("가 나가");

        assertThat(names(null, AREA + "&" + "q=" + enc("가나가"))).containsExactly("가 나가");
    }

    @Test
    @DisplayName("검색어와 장소 이름의 띄어쓰기 차이를 무시한다")
    void ignoresSpacing() throws Exception {
        places.place("공차 강남점");
        places.place("공 차 홍대점");

        List<String> spaced = names(null, AREA + "&q=" + enc("공 차"));
        List<String> joined = names(null, AREA + "&q=" + enc("공차"));
        List<String> branch = names(null, AREA + "&q=" + enc("공차강남점"));
        List<String> blank = names(null, AREA + "&q=" + enc(Character.toString(0x3000)));

        assertSoftly(softly -> {
            softly.assertThat(spaced).as("공 차").containsExactlyInAnyOrder("공 차 홍대점", "공차 강남점");
            softly.assertThat(joined).as("공차").containsExactlyInAnyOrder("공 차 홍대점", "공차 강남점");
            softly.assertThat(branch).as("공차강남점").containsExactly("공차 강남점");
            softly.assertThat(blank).as("공백뿐인 검색어").containsExactlyInAnyOrder("공 차 홍대점", "공차 강남점");
        });
    }

    @Test
    @DisplayName("한 글자 검색어와 대소문자가 다른 검색어로 찾는다")
    void oneLetterAndOtherCase() throws Exception {
        places.place("성수 커피");
        places.place("Bakery");

        assertThat(names(null, AREA + "&q=%EC%BB%A4")).containsExactly("성수 커피");
        assertThat(names(null, AREA + "&q=b")).containsExactly("Bakery");
        assertThat(names(null, AREA + "&q=bAKERY")).containsExactly("Bakery");
    }

    /** 위도 60도에서 경도 1도는 위도 1도의 절반 거리다. 보정하지 않으면 동쪽(0.3도)이 북쪽(0.2도)보다 멀다고 나온다. */
    @Test
    @DisplayName("중심에서 가까운 순이고 경도 간격을 보정한다. 중심을 생략하면 경계의 가운데, 거리가 같으면 ID 순이다")
    void nearestFirst() throws Exception {
        at("북", 60.2, 10);
        at("동", 60, 10.3);
        UUID first = at("같음", 60.5, 10);
        UUID second = at("같음", 60.5, 10);
        String area = "south=59&west=9&north=61&east=11";

        assertThat(names(null, area)).containsExactly("동", "북", "같음", "같음");
        assertThat(get(null, area).get("items").valueStream().map(item -> item.get("id").asString()).skip(2))
                .containsExactlyElementsOf(List.of(first, second).stream().map(UUID::toString).sorted().toList());
        assertThat(names(null, area + "&centerLatitude=60.5&centerLongitude=10")).containsExactly("같음", "같음", "북", "동");
    }

    @Test
    @DisplayName("limit까지 가까운 순으로 주고 더 있을 때만 truncated가 true다. 기본 상한은 200이다")
    void truncated() throws Exception {
        for (int i = 0; i < 201; i++) {
            at("p" + i, 37.5 + i * 0.001, 127);
        }
        String centered = AREA + "&centerLatitude=37.5&centerLongitude=127";

        assertThat(names(null, centered + "&limit=2")).containsExactly("p0", "p1");
        assertThat(get(null, centered + "&limit=2").get("truncated").asBoolean()).isTrue();
        assertThat(get(null, centered).get("items").size()).isEqualTo(200);
        assertThat(get(null, centered).get("truncated").asBoolean()).isTrue();
        String two = "south=37.5&west=126&north=37.5015&east=128&limit=2";
        assertThat(get(null, two).get("items").size()).isEqualTo(2);
        assertThat(get(null, two).get("truncated").asBoolean()).isFalse();
    }

    /**
     * 볼 수 없는 저장만 있는 장소를 보이는 장소보다 중심에 가깝게 둔다. 그래서 조건이 빠지면 items와 truncated가 모두 달라진다.
     */
    @Test
    @DisplayName("scope=following은 팔로우한 프로필의 볼 수 있는 저장만 넣고 폐업도 넣는다. 내 저장만 있는 장소는 넣지 않는다")
    void followingScope() throws Exception {
        UUID me = social.member();
        UUID friend = followed(me, social.member());
        UUID closeFriend = social.privateMember();
        social.follow(me, closeFriend, false);
        social.follow(closeFriend, me, true);
        UUID notClose = followed(me, social.member());
        UUID withdrawing = followed(me, social.profile(social.account("WITHDRAWAL_PENDING"), "PUBLIC"));
        UUID restricted = followed(me, social.member());
        social.restrict(restricted, null);
        UUID blocker = followed(me, social.member());
        social.block(blocker, me);
        UUID blocked = followed(me, social.member());
        social.block(me, blocked);
        savedBy(me, "내 저장", "PUBLIC", 37.5);
        savedBy(social.member(), "팔로우 안 함", "PUBLIC", 37.5);
        savedBy(friend, "나만 보기", "PRIVATE", 37.5);
        savedBy(notClose, "친한 친구 아님", "CLOSE_FRIENDS", 37.5);
        savedBy(withdrawing, "탈퇴 예약", "PUBLIC", 37.5);
        savedBy(restricted, "노출 제한", "PUBLIC", 37.5);
        savedBy(blocker, "나를 차단", "PUBLIC", 37.5);
        savedBy(blocked, "내가 차단", "PUBLIC", 37.5);
        places.record(friend, at("저장 안 함", 37.5, 127)).memo("메모").insert();
        savedBy(friend, "공개", "PUBLIC", 37.6);
        savedBy(closeFriend, "친한 친구", "CLOSE_FRIENDS", 37.7);
        UUID closed = places.moveTo(places.place("폐업", "CLOSED"), 37.8, 127);
        places.record(friend, closed).saved(FixedTestClock.NOW, "star").insert();
        String query = AREA + "&scope=following&centerLatitude=37.5&centerLongitude=127&limit=3";

        JsonNode body = get(me, query);

        assertThat(body.get("items").valueStream().map(item -> item.get("name").asString()))
                .containsExactly("공개", "친한 친구", "폐업");
        assertThat(body.get("truncated").asBoolean()).isFalse();
        assertThat(body.get("items").valueStream())
                .allMatch(item -> item.get("viewer").get("savedByFollowing").asBoolean());
        assertThat(body.get("items").get(2).get("businessStatus").asString()).isEqualTo("closed");
    }

    @ParameterizedTest
    @ValueSource(strings = {"west=126&north=38&east=128", "south=38&west=126&north=37&east=128", "south=37&west=128&north=38&east=126",
        "south=-90.1&west=126&north=38&east=128", "south=37&west=-180.1&north=38&east=128", "south=37&west=126&north=90.1&east=128",
        "south=37&west=126&north=38&east=180.1", "south=NaN&west=126&north=38&east=128", "south=37&west=126&north=Infinity&east=128",
        "south=1d&west=126&north=38&east=128", "south=&west=126&north=38&east=128", AREA + "&south=37", AREA + "&centerLatitude=37",
        AREA + "&centerLongitude=127", AREA + "&centerLatitude=91&centerLongitude=127", AREA + "&centerLatitude=37&centerLongitude=181",
        // 소수 자리가 많아 double로 바꾸면 같아지는 뒤집힌 경계
        "south=37.0000000000000001&west=126&north=37&east=128", "south=37&west=127.0000000000000001&north=38&east=127",
        AREA + "&limit=0", AREA + "&limit=201", AREA + "&limit=1.5", AREA + "&scope=", AREA + "&scope=all", AREA + "&q=%00"})
    @DisplayName("경계, 중심, limit, scope, 검색어가 잘못되면 400 VALIDATION_FAILED다")
    void invalidRequests(String query) throws Exception {
        social.assertError(social.send("GET", "/places/map?" + query, null, null), 400, "VALIDATION_FAILED");
    }

    @Test
    @DisplayName("비회원의 scope=following은 401이고 다른 값 오류보다 먼저다. 잘못된 토큰은 일반 탐색에서도 401이다")
    void authentication() throws Exception {
        social.assertError(social.send("GET", "/places/map?" + AREA + "&scope=following", null, null), 401, "AUTHENTICATION_REQUIRED");
        social.assertError(social.send("GET", "/places/map?scope=following", null, null), 401, "AUTHENTICATION_REQUIRED");
        social.assertError(social.send("GET", "/places/map?south=38&west=126&north=37&east=128&scope=following", null, null),
                401, "AUTHENTICATION_REQUIRED");
        social.assertError(social.send("GET", "/places/map?" + AREA + "&scope=all&limit=0", null, null), 400, "VALIDATION_FAILED");
        social.assertError(social.send("GET", "/places/map?" + AREA, "Bearer broken", null), 401, "AUTHENTICATION_REQUIRED");
        social.assertError(social.send("GET", "/places/map?" + AREA + "&scope=all", "Bearer broken", null), 401, "AUTHENTICATION_REQUIRED");
    }

    private UUID followed(UUID me, UUID other) {
        social.follow(me, other, false);
        return other;
    }

    private void savedBy(UUID profile, String name, String visibility, double latitude) {
        places.record(profile, at(name, latitude, 127)).saved(FixedTestClock.NOW, "star").visibility(visibility).insert();
    }

    private UUID at(String name, double latitude, double longitude) {
        return places.moveTo(places.place(name), latitude, longitude);
    }

    private JsonNode get(UUID viewer, String query) throws Exception {
        HttpResponse<String> res = social.send("GET", "/places/map?" + query, viewer == null ? null : social.bearer(viewer), null);
        assertThat(res.statusCode()).isEqualTo(200);
        social.assertNoStore(res);
        return social.body(res);
    }

    private List<String> names(UUID viewer, String query) throws Exception {
        return get(viewer, query).get("items").valueStream().map(item -> item.get("name").asString()).toList();
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
