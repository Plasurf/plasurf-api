package com.plasurf.api.record.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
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
 * 장소 하나의 내 기록 조회.
 * 기준: plasurf-docs design/api/places-and-records.md "내 장소 기록 조회", "장소 기록과 대표 리뷰 응답 형식",
 *       design/api/openapi/member/records.yaml getMyPlaceRecord, components.yaml PlaceRecord, OwnReview
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("내 장소 기록 조회 API")
class MyPlaceRecordControllerTest {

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
        return f.send("GET", "/me/place-records/" + placeId, authorization, null);
    }

    @Test
    @DisplayName("기록이 없으면 기본값을 돌려주고 행을 만들지 않는다")
    void defaultRecord() throws Exception {
        UUID place = p.place("처음 보는 곳");
        p.record(f.member(), place).saved(SocialFixture.NOW, "star").memo("남의 메모").insert();

        HttpResponse<String> res = get(f.bearer(me), place.toString());

        assertThat(res.statusCode()).isEqualTo(200);
        f.assertNoStore(res);
        JsonNode body = f.body(res);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("placeId", "saved", "savedPlaceIconCode", "memo", "visitStatus", "visibility",
                "representativeReview");
        assertThat(body.get("placeId").asString()).isEqualTo(place.toString());
        assertThat(body.get("saved").asBoolean()).isFalse();
        for (String field : List.of("savedPlaceIconCode", "memo", "visitStatus", "representativeReview")) {
            assertThat(body.get(field).isNull()).as(field).isTrue();
        }
        assertThat(body.get("visibility").asString()).isEqualTo("public");
        assertThat(p.recordRow(me, place)).isNull();
    }

    @Test
    @DisplayName("기록이 있으면 저장, 아이콘, 메모, 방문 상태, 공개 범위, 노출 제한된 리뷰까지 그대로 준다. 폐업 장소도 같다")
    void existingRecord() throws Exception {
        UUID place = p.place("폐업한 곳", "CLOSED");
        UUID review = UUID.randomUUID();
        UUID first = p.media(me, "READY", null);
        UUID second = p.media(me, "READY", null);
        p.record(me, place).saved(SocialFixture.NOW, "coffee").memo("메모").status("WANT_TO_VISIT").visibility("CLOSE_FRIENDS")
                .review(review, 7, new BigDecimal("3.5"), "본문", List.of(second, first)).insert();
        p.restrictReview(review, me);

        JsonNode body = f.body(get(f.bearer(me), place.toString()));

        assertThat(body.get("saved").asBoolean()).isTrue();
        assertThat(body.get("savedPlaceIconCode").asString()).isEqualTo("coffee");
        assertThat(body.get("memo").asString()).isEqualTo("메모");
        assertThat(body.get("visitStatus").asString()).isEqualTo("wantToGo");
        assertThat(body.get("visibility").asString()).isEqualTo("closeFriends");
        JsonNode rev = body.get("representativeReview");
        assertThat(rev.propertyNames()).containsExactlyInAnyOrder("id", "rating", "text", "photos", "createdAt", "updatedAt", "version", "restricted");
        assertThat(rev.get("id").asString()).isEqualTo(review.toString());
        assertThat(rev.get("rating").decimalValue()).isEqualByComparingTo("3.5");
        assertThat(rev.get("text").asString()).isEqualTo("본문");
        assertThat(rev.get("version").asString()).isEqualTo("7");
        assertThat(rev.get("restricted").asBoolean()).isTrue();
        assertThat(rev.get("createdAt").asString()).isEqualTo(PlaceFixture.REVIEW_CREATED.toString());
        assertThat(rev.get("updatedAt").asString()).isEqualTo(PlaceFixture.REVIEW_UPDATED.toString());
        assertThat(rev.get("photos").get(0).get("id").asString()).isEqualTo(second.toString());
        assertThat(rev.get("photos").get(0).get("accessPath").asString())
                .isEqualTo("/representative-reviews/" + review + "/photos/" + second);
        assertThat(rev.get("photos").get(1).get("id").asString()).isEqualTo(first.toString());
    }

    @Test
    @DisplayName("다른 프로필의 기록은 읽지 않는다: 같은 계정의 다른 프로필로 열면 기본값이다")
    void tokenProfileOnly() throws Exception {
        UUID place = p.place("장소");
        p.record(me, place).saved(SocialFixture.NOW, null).insert();
        UUID sibling = f.profile(jdbc.queryForObject("SELECT account_id FROM profiles WHERE id = ?", UUID.class, me), "PUBLIC");

        assertThat(f.body(get(f.bearer(sibling), place.toString())).get("saved").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("장소가 없으면 404, 토큰이 없으면 경로 ID가 잘못돼도 401, 토큰이 있고 경로 ID가 UUID가 아니면 400이다")
    void errors() throws Exception {
        f.assertError(get(f.bearer(me), UUID.randomUUID().toString()), 404, "NOT_FOUND");
        f.assertError(get(null, "xyz"), 401, "AUTHENTICATION_REQUIRED");
        f.assertError(get(f.bearer(me), "xyz"), 400, "VALIDATION_FAILED");
        assertThat(p.recordCount()).isZero();
    }
}
