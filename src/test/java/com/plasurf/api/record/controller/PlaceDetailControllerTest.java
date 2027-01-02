package com.plasurf.api.record.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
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
 * 장소 상세를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/places-and-records.md "장소 상세 조회", "장소 응답 형식", design/api/openapi/member/places.yaml getPlace,
 *       PlaceDetail, PlacePublicDetail, PlaceDetailViewer, policies/product-policy.md "장소 저장 사실과 대표 리뷰"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("장소 상세 API")
class PlaceDetailControllerTest {

    /** src/test/resources/config/application.yml plasurf.place-photo-base-url */
    private static final String PHOTO_BASE = "https://photos.test.invalid/media/";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private SocialFixture f;
    private PlaceFixture p;
    private UUID me;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        p = new PlaceFixture(jdbc);
        p.clear(f);
        me = f.member();
    }

    @AfterEach
    void tearDown() {
        p.clear(f);
    }

    private HttpResponse<String> get(String authorization, String placeId) throws Exception {
        return f.send("GET", "/places/" + placeId, authorization, null);
    }

    private JsonNode detail(UUID viewer, UUID place) throws Exception {
        HttpResponse<String> res = get(viewer == null ? null : f.bearer(viewer), place.toString());
        assertThat(res.statusCode()).isEqualTo(200);
        f.assertNoStore(res);
        return f.body(res);
    }

    @Test
    @DisplayName("비회원은 place 전체와 viewer null, myRecord null을 받는다. 사진은 순번 순서이고 첫 사진이 photo다")
    void guest() throws Exception {
        UUID place = p.place("오후 책방");
        p.details(place, "동네 서점", "서울 종로구 길 1", "서울 종로구 동 1-1", "2층", "서울특별시", "종로구", null);
        p.photo(place, 2, "places/b.webp");
        p.photo(place, 1, "places/a.webp");
        p.record(me, place).saved(SocialFixture.NOW, null).insert();

        JsonNode body = detail(null, place);

        assertThat(body.propertyNames()).containsExactlyInAnyOrder("place", "viewer", "myRecord");
        assertThat(body.get("viewer").isNull()).isTrue();
        assertThat(body.get("myRecord").isNull()).isTrue();
        JsonNode placeNode = body.get("place");
        assertThat(placeNode.propertyNames()).containsExactlyInAnyOrder("id", "name", "roadAddress", "lotAddress", "region", "position",
                "primaryCategory", "businessStatus", "photo", "description", "photos", "locationDetail", "categories", "labels");
        assertThat(placeNode.get("id").asString()).isEqualTo(place.toString());
        assertThat(placeNode.get("name").asString()).isEqualTo("오후 책방");
        assertThat(placeNode.get("description").asString()).isEqualTo("동네 서점");
        assertThat(placeNode.get("roadAddress").asString()).isEqualTo("서울 종로구 길 1");
        assertThat(placeNode.get("lotAddress").asString()).isEqualTo("서울 종로구 동 1-1");
        assertThat(placeNode.get("locationDetail").asString()).isEqualTo("2층");
        assertThat(placeNode.get("region").get("sido").asString()).isEqualTo("서울특별시");
        assertThat(placeNode.get("region").get("eupmyeondong").isNull()).isTrue();
        assertThat(placeNode.get("position").get("latitude").asDouble()).isEqualTo(37.5);
        assertThat(placeNode.get("businessStatus").asString()).isEqualTo("operating");
        assertThat(placeNode.get("photo").get("url").asString()).isEqualTo(PHOTO_BASE + "places/a.webp");
        assertThat(urls(placeNode.get("photos"))).containsExactly(PHOTO_BASE + "places/a.webp", PHOTO_BASE + "places/b.webp");
    }

    @Test
    @DisplayName("사진, 주소, 행정구역, 소개, 상세 위치, 레이블이 없으면 photo, 주소, region, description, locationDetail은 null이고 photos와 labels는 []다")
    void emptyOptionalFields() throws Exception {
        JsonNode placeNode = detail(null, p.place("빈 장소")).get("place");

        for (String field : List.of("photo", "roadAddress", "lotAddress", "region", "description", "locationDetail")) {
            assertThat(placeNode.get(field).isNull()).as(field).isTrue();
        }
        assertThat(placeNode.get("photos").size()).isZero();
        assertThat(placeNode.get("labels").size()).isZero();
        assertThat(placeNode.get("categories").size()).isEqualTo(1);
    }

    @Test
    @DisplayName("categories는 대표를 포함해 sort_order, code 순서이고 비활성도 연결이 있으면 보인다. labels는 code 순서다")
    void categoriesAndLabels() throws Exception {
        UUID place = p.place("분류 많은 곳");
        p.assignCategory(place, p.category("z_cafe", "카페", "cup", -1, true), false);
        p.assignCategory(place, p.category("a_old", "옛 분류", "star", 5, false), false);
        p.assignCategory(place, p.category("b_bar", "바", "glass", 5, true), false);
        p.assignLabel(place, p.label("quiet", "조용함", true));
        p.assignLabel(place, p.label("parking", "주차", false));

        JsonNode placeNode = detail(me, place).get("place");

        List<String> codes = new ArrayList<>();
        placeNode.get("categories").forEach(c -> codes.add(c.get("code").asString()));
        assertThat(codes.getFirst()).isEqualTo("z_cafe");
        assertThat(codes.subList(2, 4)).containsExactly("a_old", "b_bar");
        assertThat(codes.get(1)).isEqualTo(placeNode.get("primaryCategory").get("code").asString());
        assertThat(placeNode.get("categories").get(0).propertyNames()).containsExactlyInAnyOrder("code", "name", "iconCode");
        assertThat(placeNode.get("labels").get(0).propertyNames()).containsExactlyInAnyOrder("code", "name");
        assertThat(placeNode.get("labels").get(0).get("code").asString()).isEqualTo("parking");
        assertThat(placeNode.get("labels").get(1).get("code").asString()).isEqualTo("quiet");
    }

    @Test
    @DisplayName("회원은 viewer 여섯 필드를 받고, 기록이 없으면 myRecord는 null이며 행을 만들지 않는다")
    void memberWithoutRecord() throws Exception {
        UUID place = p.place("처음 보는 곳");

        JsonNode body = detail(me, place);

        JsonNode viewer = body.get("viewer");
        assertThat(viewer.propertyNames()).containsExactlyInAnyOrder("savedByMe", "savedByFollowing", "savedProfileCount", "visitStatus",
                "followingSavedProfileCount", "followingReviewCount");
        assertThat(viewer.get("savedByMe").asBoolean()).isFalse();
        assertThat(viewer.get("savedByFollowing").asBoolean()).isFalse();
        assertThat(viewer.get("savedProfileCount").asLong()).isZero();
        assertThat(viewer.get("visitStatus").isNull()).isTrue();
        assertThat(viewer.get("followingSavedProfileCount").asLong()).isZero();
        assertThat(viewer.get("followingReviewCount").asLong()).isZero();
        assertThat(body.get("myRecord").isNull()).isTrue();
        assertThat(p.recordCount()).isZero();
    }

    @Test
    @DisplayName("내 기록이 있으면 myRecord에 노출 제한된 리뷰와 나만 보기 공개 범위까지 그대로 주고, viewer의 내 저장 표시와 방문 상태가 맞다")
    void memberWithRecord() throws Exception {
        UUID place = p.place("내가 저장한 곳", "CLOSED");
        UUID review = UUID.randomUUID();
        UUID media = p.media(me, "READY", null);
        p.record(me, place).saved(SocialFixture.NOW, "heart").memo("메모").status("VISITED").visibility("PRIVATE")
                .review(review, 3, new BigDecimal("4.5"), "좋다", List.of(media)).insert();
        p.restrictReview(review, me);

        JsonNode body = detail(me, place);

        assertThat(body.get("place").get("businessStatus").asString()).isEqualTo("closed");
        assertThat(body.get("viewer").get("savedByMe").asBoolean()).isTrue();
        assertThat(body.get("viewer").get("savedProfileCount").asLong()).as("내 저장은 공개 범위와 관계없이 센다").isEqualTo(1);
        assertThat(body.get("viewer").get("visitStatus").asString()).isEqualTo("visited");
        JsonNode record = body.get("myRecord");
        assertThat(record.get("saved").asBoolean()).isTrue();
        assertThat(record.get("savedPlaceIconCode").asString()).isEqualTo("heart");
        assertThat(record.get("memo").asString()).isEqualTo("메모");
        assertThat(record.get("visibility").asString()).isEqualTo("private");
        assertThat(record.get("representativeReview").get("id").asString()).isEqualTo(review.toString());
        assertThat(record.get("representativeReview").get("version").asString()).isEqualTo("3");
        assertThat(record.get("representativeReview").get("restricted").asBoolean()).isTrue();
        assertThat(record.get("representativeReview").get("photos").get(0).get("id").asString()).isEqualTo(media.toString());
    }

    @Test
    @DisplayName("지인 저장 수와 지인 리뷰 수는 팔로우하고 지금 열람할 수 있는 것만 센다. 내 저장과 팔로우하지 않는 저장은 전체 수에만 든다")
    void followingCounts() throws Exception {
        UUID place = p.place("지인이 간 곳");
        p.record(me, place).saved(SocialFixture.NOW, null).insert();
        UUID stranger = f.member();
        p.record(stranger, place).saved(SocialFixture.NOW, null).review(UUID.randomUUID(), 1, null, "모르는 사람", List.of()).insert();

        UUID publicSaver = followed();
        p.record(publicSaver, place).saved(SocialFixture.NOW, null).review(UUID.randomUUID(), 1, null, "공개", List.of()).insert();
        UUID reviewOnly = followed();
        p.record(reviewOnly, place).review(UUID.randomUUID(), 1, new BigDecimal("3"), null, List.of()).insert();
        UUID closeFriend = followed();
        f.follow(closeFriend, me, SocialFixture.NOW);
        p.record(closeFriend, place).saved(SocialFixture.NOW, null).visibility("CLOSE_FRIENDS").insert();
        UUID notCloseFriend = followed();
        p.record(notCloseFriend, place).saved(SocialFixture.NOW, null).visibility("CLOSE_FRIENDS")
                .review(UUID.randomUUID(), 1, null, "친한 친구만", List.of()).insert();
        UUID onlyMe = followed();
        p.record(onlyMe, place).saved(SocialFixture.NOW, null).visibility("PRIVATE").insert();
        UUID blocked = followed();
        p.record(blocked, place).saved(SocialFixture.NOW, null).review(UUID.randomUUID(), 1, null, "차단", List.of()).insert();
        f.block(blocked, me);
        UUID restricted = followed();
        p.record(restricted, place).saved(SocialFixture.NOW, null).insert();
        f.restrict(restricted, null);
        UUID restrictedReview = followed();
        UUID hiddenReview = UUID.randomUUID();
        p.record(restrictedReview, place).saved(SocialFixture.NOW, null).review(hiddenReview, 1, null, "제한된 리뷰", List.of()).insert();
        p.restrictReview(hiddenReview, restrictedReview);
        UUID unsavedOther = followed();
        p.record(unsavedOther, p.place("다른 곳")).saved(SocialFixture.NOW, null).insert();

        JsonNode viewer = detail(me, place).get("viewer");

        // 지인 저장: publicSaver, closeFriend, restrictedReview(저장 사실은 리뷰 제한과 별개)
        assertThat(viewer.get("followingSavedProfileCount").asLong()).isEqualTo(3);
        // 지인 리뷰: publicSaver, reviewOnly
        assertThat(viewer.get("followingReviewCount").asLong()).isEqualTo(2);
        assertThat(viewer.get("savedByFollowing").asBoolean()).isTrue();
        // 전체 저장: 나, stranger, publicSaver, closeFriend, restrictedReview
        assertThat(viewer.get("savedProfileCount").asLong()).isEqualTo(5);
    }

    @Test
    @DisplayName("없는 장소는 404, 경로 ID가 UUID가 아니면 400이다. 잘못된 토큰은 경로 오류보다 먼저 401이고, 삭제된 프로필의 토큰은 409다")
    void errors() throws Exception {
        f.assertError(get(null, UUID.randomUUID().toString()), 404, "NOT_FOUND");
        f.assertError(get(f.bearer(me), UUID.randomUUID().toString()), 404, "NOT_FOUND");
        f.assertError(get(null, "xyz"), 400, "VALIDATION_FAILED");
        f.assertError(get("Bearer broken", "xyz"), 401, "AUTHENTICATION_REQUIRED");
        UUID place = p.place("장소");
        String token = f.bearer(me);
        f.deleteProfile(me);
        f.assertError(get(token, place.toString()), 409, "PROFILE_UNAVAILABLE");
    }

    private UUID followed() {
        UUID profile = f.member();
        f.follow(me, profile, false);
        return profile;
    }

    private static List<String> urls(JsonNode photos) {
        List<String> urls = new ArrayList<>();
        photos.forEach(photo -> urls.add(photo.get("url").asString()));
        return urls;
    }
}
