package com.plasurf.api.place.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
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
 * 서명 설정이 있을 때 장소 응답의 사진 url을 실제 DB와 HTTP로 확인한다. 서명 값 자체는 infra/storage의 단위 테스트가 확인한다.
 * 기준: plasurf-docs design/data-lifecycle.md "열람과 서명 URL"(공용 장소 사진 5분), design/api/places-and-records.md "장소 응답 형식"
 *
 * 주의: 설정이 다른 Spring 컨텍스트가 하나 더 생기므로 서명 주소를 보는 API 테스트는 이 클래스에 모은다.
 *       테스트 전역 설정의 기준 주소는 비운다. 서명 설정과 함께 있으면 앱이 시작하지 않는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "plasurf.place-photo-base-url=",
        "plasurf.storage.media-bucket=test-media",
        "plasurf.storage.uploads-bucket=test-uploads",
        "plasurf.storage.hmac-access-id=test-only-access-id",
        "plasurf.storage.hmac-secret=test-only-hmac-secret-000000000000"})
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("장소 응답의 서명 사진 주소")
class SignedPlacePhotoResponseTest {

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
    @DisplayName("비회원의 지도와 상세는 사진마다 서명 주소를 주고 상세는 순번 순서다")
    void signedUrlsForGuest() throws Exception {
        UUID place = places.place("사진 있는 곳");
        places.photo(place, 2, "places/b.webp");
        places.photo(place, 1, "places/a.webp");

        JsonNode card = get("/places/map?south=37&west=126&north=38&east=128").get("items").get(0);
        JsonNode detail = get("/places/" + place).get("place");

        assertSigned(card.get("photo"), "places/a.webp");
        assertSigned(detail.get("photo"), "places/a.webp");
        assertThat(detail.get("photos").size()).isEqualTo(2);
        assertSigned(detail.get("photos").get(0), "places/a.webp");
        assertSigned(detail.get("photos").get(1), "places/b.webp");
    }

    @Test
    @DisplayName("사진이 없으면 photo는 null, photos는 []다")
    void noPhoto() throws Exception {
        UUID place = places.place("사진 없는 곳");

        JsonNode card = get("/places/map?south=37&west=126&north=38&east=128").get("items").get(0);
        JsonNode detail = get("/places/" + place).get("place");

        assertThat(card.get("photo").isNull()).isTrue();
        assertThat(detail.get("photo").isNull()).isTrue();
        assertThat(detail.get("photos").size()).isZero();
    }

    private static void assertSigned(JsonNode photo, String key) {
        assertThat(photo.isNull()).as("photo").isFalse();
        assertThat(photo.get("url").asString()).matches("\\Qhttps://storage.googleapis.com/test-media/" + key
                + "?X-Goog-Algorithm=GOOG4-HMAC-SHA256"
                + "&X-Goog-Credential=test-only-access-id%2F20261211%2Fauto%2Fstorage%2Fgoog4_request"
                + "&X-Goog-Date=20261211T030000Z&X-Goog-Expires=300&X-Goog-SignedHeaders=host&X-Goog-Signature=\\E[0-9a-f]{64}");
    }

    private JsonNode get(String path) throws Exception {
        HttpResponse<String> res = social.send("GET", path, null, null);
        assertThat(res.statusCode()).isEqualTo(200);
        return social.body(res);
    }
}
