package com.plasurf.api.record.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.social.controller.SocialFixture;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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

/** 기준: plasurf-docs design/api/profiles.md "프로필이 저장한 장소 조회", policies/product-policy.md "장소 저장 사실과 대표 리뷰" */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("프로필이 저장한 장소 API")
class ProfileSavedPlacesControllerTest {

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private SocialFixture f;
    private PlaceFixture p;
    private UUID me;
    private UUID target;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        p = new PlaceFixture(jdbc);
        p.clear(f);
        me = f.member();
        target = f.member();
    }

    @AfterEach
    void tearDown() {
        p.clear(f);
    }

    private UUID saved(UUID profile, String name, String visibility, Instant at) {
        UUID place = p.place(name);
        p.record(profile, place).saved(at, null).visibility(visibility).insert();
        return place;
    }

    private HttpResponse<String> get(UUID viewer, Object profile, String query) throws Exception {
        return f.send("GET", "/profiles/" + profile + "/saved-places" + query, f.bearer(viewer), null);
    }

    private List<UUID> ids(UUID viewer, UUID profile, String query) throws Exception {
        List<UUID> ids = f.allItems(viewer, "/profiles/" + profile + "/saved-places" + query, 1).stream()
                .map(item -> UUID.fromString(item.get("place").get("id").asString())).toList();
        assertThat(ids).doesNotHaveDuplicates();
        return ids;
    }

    @Test
    @DisplayName("저장마다의 공개 범위를 지키고, 내 목록은 노출 제한 중이어도 모두 본다")
    void appliesRecordVisibility() throws Exception {
        UUID open = saved(target, "전체", "PUBLIC", NOW.minusSeconds(1));
        UUID close = saved(target, "친한", "CLOSE_FRIENDS", NOW.minusSeconds(2));
        UUID secret = saved(target, "나만", "PRIVATE", NOW.minusSeconds(3));
        p.record(target, p.place("메모만")).memo("저장 안 함").insert();
        UUID stranger = f.member();
        UUID follower = f.member();
        f.follow(follower, target, false);
        // 대상이 맞팔로우만 하고 친한 친구로 지정하지 않으면 친한 친구 공개는 안 열린다.
        f.follow(target, follower, false);
        // 열람자가 대상을 친한 친구로 지정한 것은 대상의 기록을 열지 않는다.
        f.follow(me, target, true);
        UUID friend = f.member();
        f.follow(target, friend, true);

        assertThat(ids(stranger, target, "")).containsExactly(open);
        assertThat(ids(follower, target, "")).containsExactly(open);
        assertThat(ids(me, target, "")).containsExactly(open);
        assertThat(ids(friend, target, "")).containsExactly(open, close);
        f.restrict(target, null);
        assertThat(ids(target, target, "")).containsExactly(open, close, secret);
    }

    @Test
    @DisplayName("비공개 프로필은 팔로워만, 차단 관계는 누구도 못 열고, 숨겨진 프로필은 404다")
    void enforcesListAccess() throws Exception {
        UUID empty = f.member();
        assertThat(f.body(get(me, empty, "")).get("items")).isEmpty();
        saved(target, "전체", "PUBLIC", NOW);

        f.setVisibility(target, "PRIVATE");
        f.assertError(get(me, target, ""), 403, "FORBIDDEN");
        f.follow(me, target, false);
        assertThat(f.body(get(me, target, "")).get("items")).hasSize(1);

        UUID blocked = f.member();
        UUID blocking = f.member();
        f.block(me, blocked);
        f.block(blocking, me);
        f.assertError(get(me, blocked, ""), 403, "FORBIDDEN");
        f.assertError(get(me, blocking, ""), 403, "FORBIDDEN");

        UUID restricted = f.member();
        UUID leaving = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
        UUID deleted = f.member();
        f.restrict(restricted, null);
        f.deleteProfile(deleted);
        for (UUID hidden : List.of(restricted, leaving, deleted, UUID.randomUUID())) {
            f.assertError(get(me, hidden, ""), 404, "NOT_FOUND");
        }
    }

    @Test
    @DisplayName("장소 요약은 열람자 기준이고 아이콘은 저장 아이콘, 없으면 대표 카테고리 아이콘이다")
    void returnsEffectiveIcon() throws Exception {
        UUID plain = saved(target, "기본", "PUBLIC", NOW.minusSeconds(2));
        UUID starred = p.place("별");
        p.record(target, starred).saved(NOW.minusSeconds(1), "star").insert();
        p.record(me, plain).saved(NOW, "heart").insert();

        HttpResponse<String> res = get(me, target, "");

        f.assertNoStore(res);
        JsonNode items = f.body(res).get("items");
        assertThat(items).extracting(item -> item.get("effectiveIconCode").asString()).containsExactly("star", "book");
        assertThat(items.get(0).get("place").get("viewer").get("savedByMe").asBoolean()).isFalse();
        assertThat(items.get(1).get("place").get("viewer").get("savedByMe").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("저장 시각 내림차순, 같으면 장소 ID 내림차순이고 동률이 페이지 경계에 걸려도 이어진다")
    void ordersBySavedAt() throws Exception {
        List<UUID> tied = Stream.of("a", "b", "c").map(name -> saved(target, name, "PUBLIC", NOW.minusSeconds(10)))
                .sorted(Comparator.comparing(UUID::toString).reversed()).toList();
        UUID newest = saved(target, "d", "PUBLIC", NOW);

        assertThat(ids(me, target, "")).containsExactly(newest, tied.get(0), tied.get(1), tied.get(2));
    }

    @Test
    @DisplayName("q는 장소 이름 부분 일치이고 특수문자는 글자 그대로이며, 거른 뒤 페이지를 나눈다")
    void filtersBeforePaging() throws Exception {
        UUID older = saved(target, "Blue_Cafe", "PUBLIC", NOW.minusSeconds(3));
        UUID other = saved(target, "서점", "PUBLIC", NOW.minusSeconds(2));
        UUID newer = saved(target, "blue 100% cafe", "PUBLIC", NOW.minusSeconds(1));
        saved(target, "blue 비밀", "PRIVATE", NOW);

        assertThat(ids(me, target, "?q=%20BLUE%20")).containsExactly(newer, older);
        assertThat(ids(me, target, "?q=_")).containsExactly(older);
        assertThat(ids(me, target, "?q=%25")).containsExactly(newer);
        assertThat(ids(me, target, "?q=%20")).containsExactly(newer, other, older);
        assertThat(ids(me, target, "?q=" + URLEncoder.encode("서", StandardCharsets.UTF_8))).containsExactly(other);
    }

    @Test
    @DisplayName("검색어와 장소 이름의 띄어쓰기 차이를 무시한다")
    void ignoresSpacing() throws Exception {
        UUID gangnam = saved(target, "공차 강남점", "PUBLIC", NOW.minusSeconds(2));
        UUID hongdae = saved(target, "공 차 홍대점", "PUBLIC", NOW.minusSeconds(1));

        List<UUID> spaced = ids(me, target, "?q=" + enc("공 차"));
        List<UUID> joined = ids(me, target, "?q=" + enc("공차"));
        List<UUID> branch = ids(me, target, "?q=" + enc("공차강남점"));

        assertSoftly(softly -> {
            softly.assertThat(spaced).as("공 차").containsExactly(hongdae, gangnam);
            softly.assertThat(joined).as("공차").containsExactly(hongdae, gangnam);
            softly.assertThat(branch).as("공차강남점").containsExactly(gangnam);
        });
    }

    @Test
    @DisplayName("띄어쓰기만 다른 검색어에 커서를 이어 쓸 수 있고, 조회 조건이 q인 예전 커서는 400 INVALID_CURSOR다")
    void cursorOfSpacedAndOldSearch() throws Exception {
        saved(target, "공차 1", "PUBLIC", NOW.minusSeconds(1));
        UUID older = saved(target, "공 차 2", "PUBLIC", NOW.minusSeconds(2));
        String cursor = f.body(get(me, target, "?limit=1&q=" + enc("공차"))).get("nextCursor").asString();
        String old = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).replace("\"nameKey\"", "\"q\"");
        assertThat(old).contains("\"q\":\"공차\"");

        JsonNode next = f.body(get(me, target, "?limit=1&q=" + enc("공 차") + "&cursor=" + cursor)).get("items");

        assertThat(next).extracting(item -> item.get("place").get("id").asString()).containsExactly(older.toString());
        f.assertError(get(me, target, "?limit=1&q=" + enc("공차") + "&cursor="
                + Base64.getUrlEncoder().withoutPadding().encodeToString(old.getBytes(StandardCharsets.UTF_8))), 400, "INVALID_CURSOR");
    }

    @Test
    @DisplayName("검색어 없이 받은 커서의 조회 조건은 비어 있고 이어서 읽는다")
    void cursorWithoutSearchTermIsUnchanged() throws Exception {
        saved(target, "가", "PUBLIC", NOW.minusSeconds(1));
        saved(target, "나", "PUBLIC", NOW.minusSeconds(2));

        String cursor = f.body(get(me, target, "?limit=1")).get("nextCursor").asString();

        assertThat(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)).contains("\"c\":{}");
        assertThat(get(me, target, "?limit=1&cursor=" + cursor).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("인증, limit, q, cursor, 프로필 순서로 검사하고 커서는 프로필과 q에 묶인다")
    void checksInOrderAndBindsCursor() throws Exception {
        UUID unknown = UUID.randomUUID();
        f.assertError(f.send("GET", "/profiles/" + unknown + "/saved-places?limit=0", null, null), 401, "AUTHENTICATION_REQUIRED");
        for (String query : List.of("?limit=0&cursor=x", "?q=%00&cursor=x", "?q=a&q=a")) {
            f.assertError(get(me, unknown, query), 400, "VALIDATION_FAILED");
        }
        f.assertError(get(me, unknown, "?cursor=x"), 400, "INVALID_CURSOR");

        saved(target, "cafe1", "PUBLIC", NOW);
        saved(target, "cafe2", "PUBLIC", NOW);
        UUID other = f.member();
        String cursor = f.body(get(me, target, "?q=cafe&limit=1")).get("nextCursor").asString();
        assertThat(get(me, target, "?q=%20cafe%20&cursor=" + cursor).statusCode()).isEqualTo(200);
        f.assertError(get(me, target, "?q=caf&cursor=" + cursor), 400, "INVALID_CURSOR");
        f.assertError(get(me, target, "?cursor=" + cursor), 400, "INVALID_CURSOR");
        f.assertError(get(me, other, "?q=cafe&cursor=" + cursor), 400, "INVALID_CURSOR");
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
