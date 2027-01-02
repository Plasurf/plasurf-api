package com.plasurf.api.media.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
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

/** HMAC 키가 없는 로컬 기본 설정. 근거: 이슈 #134, plasurf-docs design/api/README.md "오류와 재시도"(503) */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("서명 설정이 없는 회원 이미지 API")
class MediaControllerUnconfiguredTest {

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private SocialFixture f;
    private PlaceFixture p;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        p = new PlaceFixture(jdbc);
        p.clear(f);
    }

    @AfterEach
    void tearDown() {
        p.clear(f);
    }

    @Test
    @DisplayName("발급과 미리보기는 503이고 발급은 행을 만들지 않는다. 상태 조회는 된다")
    void unavailable() throws Exception {
        UUID me = f.member();
        String token = f.bearer(me);

        f.assertError(f.send("POST", "/media/uploads", token, "{\"contentType\":\"image/jpeg\",\"sizeBytes\":1}"),
                503, "SERVICE_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM media", Long.class)).isZero();
        UUID id = p.media(me);
        f.assertError(f.send("GET", "/media/" + id + "/preview", token, null), 503, "SERVICE_UNAVAILABLE");
        HttpResponse<String> status = f.send("GET", "/media/" + id, token, null);
        assertThat(status.statusCode()).isEqualTo(200);
        assertThat(f.body(status).get("status").asString()).isEqualTo("ready");
    }

    @Test
    @DisplayName("연결된 사진 열람은 503이고, 볼 수 없거나 연결되지 않은 사진은 설정과 관계없이 404다")
    void attachedPhotos() throws Exception {
        UUID me = f.member();
        String token = f.bearer(me);
        UUID place = p.place("장소");
        UUID media = p.media(me);
        UUID review = UUID.randomUUID();
        p.record(me, place).review(review, 1, BigDecimal.ONE, "리뷰", List.of(media)).insert();
        UUID post = p.post(UUID.randomUUID(), me, place, SocialFixture.NOW);
        jdbc.update("INSERT INTO post_photos (post_id, media_id, position) VALUES (?, ?, 1)", post, media);
        p.profilePhoto(me, media);

        for (String path : List.of("/representative-reviews/" + review, "/posts/" + post, "/profiles/" + me)) {
            String photo = path.startsWith("/profiles") ? "/photo/" : "/photos/";
            f.assertError(f.send("GET", path + photo + media, token, null), 503, "SERVICE_UNAVAILABLE");
            f.assertError(f.send("GET", path + photo + UUID.randomUUID(), token, null), 404, "NOT_FOUND");
        }
    }
}
