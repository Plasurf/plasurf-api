package com.plasurf.api.media.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 리뷰, 게시글, 프로필에 연결된 사진의 열람을 실제 DB와 HTTP로 확인한다. 세 경로가 같은 준비를 써서 한 곳에 둔다.
 * 기준: plasurf-docs design/api/places-and-records.md "대표 리뷰 사진 열람", "게시글 사진 열람", "프로필 사진 열람",
 *       policies/product-policy.md "콘텐츠와 프로필의 공개 범위" (이슈 #136)
 *
 * 주의: 설정은 MediaControllerTest와 같게 둔다. 같으면 Spring 컨텍스트 하나를 같이 쓴다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "plasurf.place-photo-base-url=",
        "plasurf.storage.media-bucket=test-media",
        "plasurf.storage.uploads-bucket=test-uploads",
        "plasurf.storage.hmac-access-id=test-only-access-id",
        "plasurf.storage.hmac-secret=test-only-hmac-secret-000000000000"})
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("연결된 사진 열람 API")
class AttachedPhotoControllerTest {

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

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "PUBLIC        | PUBLIC  | NONE          | NONE    | 302 | 302",
        "PUBLIC        | PRIVATE | NONE          | NONE    | 404 | 404",
        "PUBLIC        | PRIVATE | FOLLOW        | NONE    | 302 | 302",
        "CLOSE_FRIENDS | PUBLIC  | FOLLOW        | NONE    | 404 | 302",
        "CLOSE_FRIENDS | PUBLIC  | CLOSE_FRIEND  | NONE    | 302 | 302",
        "PRIVATE       | PUBLIC  | CLOSE_FRIEND  | NONE    | 404 | 302",
        "PUBLIC        | PUBLIC  | VIEWER_BLOCKS | NONE    | 404 | 404",
        "PUBLIC        | PUBLIC  | AUTHOR_BLOCKS | NONE    | 404 | 404",
        "PUBLIC        | PUBLIC  | NONE          | CONTENT | 404 | 404",
        "PUBLIC        | PUBLIC  | NONE          | AUTHOR  | 404 | 404",
        "PRIVATE       | PRIVATE | SELF          | CONTENT | 302 | 302",
        "PRIVATE       | PRIVATE | SELF          | AUTHOR  | 302 | 302"
    })
    @DisplayName("리뷰와 게시글 사진은 그 글을 볼 수 있는 회원만 연다. 리뷰의 공개 범위는 게시글에 적용하지 않는다")
    void followsContentAccess(String recordVisibility, String profileVisibility, String relation, String restriction, int review, int post)
            throws Exception {
        UUID author = profileVisibility.equals("PUBLIC") ? f.member() : f.privateMember();
        UUID viewer = relation.equals("SELF") ? author : f.member();
        Attached a = attach(author, recordVisibility);
        switch (relation) {
            case "FOLLOW" -> f.follow(viewer, author, false);
            case "CLOSE_FRIEND" -> {
                f.follow(viewer, author, false);
                f.follow(author, viewer, true);
            }
            case "VIEWER_BLOCKS" -> f.block(viewer, author);
            case "AUTHOR_BLOCKS" -> f.block(author, viewer);
            default -> { }
        }
        if (restriction.equals("CONTENT")) {
            p.restrictReview(a.review(), author);
            p.restrictPost(a.post(), author, null);
        } else if (restriction.equals("AUTHOR")) {
            f.restrict(author, null);
        }

        assertAccess(viewer, a.reviewPath(), review);
        assertAccess(viewer, a.postPath(), post);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "PUBLIC      | OTHER         | 302",
        "PRIVATE     | OTHER         | 302",
        "PUBLIC      | VIEWER_BLOCKS | 302",
        "PUBLIC      | AUTHOR_BLOCKS | 302",
        "RESTRICTED  | OTHER         | 404",
        "WITHDRAWING | OTHER         | 404",
        "DELETED     | OTHER         | 404",
        "PUBLIC      | SELF          | 302",
        "RESTRICTED  | SELF          | 302",
        "PRIVATE     | SIBLING       | 302",
        "RESTRICTED  | SIBLING       | 302",
        "DELETED     | SIBLING       | 404"
    })
    @DisplayName("프로필 사진은 숨기지 않은 프로필이면 열리고, 본인과 같은 계정의 프로필에는 노출 제한 중에도 열린다")
    void profileAccess(String state, String relation, int status) throws Exception {
        UUID account = f.account("ACTIVE");
        // 삭제하는 경우에도 계정에 프로필이 남도록 형제를 먼저 만든다.
        UUID sibling = f.profile(account, "PUBLIC");
        UUID target = f.profile(account, state.equals("PRIVATE") ? "PRIVATE" : "PUBLIC");
        UUID viewer = switch (relation) {
            case "SELF" -> target;
            case "SIBLING" -> sibling;
            default -> f.member();
        };
        UUID media = p.media(target);
        p.profilePhoto(target, media);
        if (relation.equals("VIEWER_BLOCKS")) {
            f.block(viewer, target);
        } else if (relation.equals("AUTHOR_BLOCKS")) {
            f.block(target, viewer);
        }
        switch (state) {
            case "RESTRICTED" -> f.restrict(target, null);
            case "WITHDRAWING" -> jdbc.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = now(), "
                    + "purge_after = now() + interval '30 days' WHERE id = ?", account);
            // 삭제한 프로필에는 사진을 남길 수 없어(DB 제약) 실제 삭제처럼 연결도 비운다.
            case "DELETED" -> {
                p.profilePhoto(target, null);
                f.deleteProfile(target);
            }
            default -> { }
        }

        assertAccess(viewer, profilePath(target, media), status);
    }

    @Test
    @DisplayName("다른 글에 붙었거나 붙지 않은 이미지 ID는 내 것이어도, 없는 리소스 ID와 똑같이 404다")
    void requiresLink() throws Exception {
        UUID me = f.member();
        UUID author = f.member();
        Attached mine = attach(me, "PUBLIC");
        Attached theirs = attach(author, "PUBLIC");

        for (UUID media : List.of(mine.reviewMedia(), mine.postMedia(), mine.profileMedia(), p.media(me), p.media(author), UUID.randomUUID())) {
            assertAccess(me, "/representative-reviews/" + theirs.review() + "/photos/" + media, 404);
            assertAccess(me, "/posts/" + theirs.post() + "/photos/" + media, 404);
            assertAccess(me, profilePath(author, media), 404);
        }
        assertAccess(me, "/representative-reviews/" + UUID.randomUUID() + "/photos/" + theirs.reviewMedia(), 404);
        assertAccess(me, "/posts/" + UUID.randomUUID() + "/photos/" + theirs.postMedia(), 404);
        assertAccess(me, profilePath(UUID.randomUUID(), theirs.profileMedia()), 404);
    }

    @Test
    @DisplayName("사진을 떼거나 바꾸거나 글과 리뷰를 지우면 옛 경로는 404다")
    void forgetsOldLink() throws Exception {
        UUID author = f.member();
        UUID viewer = f.member();
        Attached a = attach(author, "PUBLIC");
        Attached deleted = attach(f.member(), "PUBLIC");
        UUID next = p.media(author);

        // 이미지는 READY로 남긴다. 상태가 아니라 연결이 없어서 404인지 보려는 것이다.
        jdbc.update("DELETE FROM profile_place_photos WHERE media_id = ?", a.reviewMedia());
        PostgresTestDatabase.migrateJdbc().update("DELETE FROM post_photos WHERE media_id = ?", a.postMedia());
        p.profilePhoto(author, next);
        jdbc.update("UPDATE profile_places SET review_id = NULL, review_version = NULL, rating = NULL, review = NULL, "
                + "review_created_at = NULL, review_updated_at = NULL WHERE review_id = ?", deleted.review());
        assertThat(f.send("DELETE", "/posts/" + deleted.post(), f.bearer(deleted.author()), null).statusCode()).isEqualTo(204);

        for (String path : List.of(a.reviewPath(), a.postPath(), a.profilePath(), deleted.reviewPath(), deleted.postPath())) {
            assertAccess(viewer, path, 404);
        }
        assertAccess(viewer, profilePath(author, next), 302);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "FAILED", "DELETING"})
    @DisplayName("연결돼 있어도 READY가 아닌 이미지는 404다")
    void requiresReady(String dbStatus) throws Exception {
        UUID author = f.member();
        Attached a = attach(author, "PUBLIC");
        PostgresTestDatabase.migrateJdbc().update("UPDATE media SET status = ?, error_code = ?",
                dbStatus, dbStatus.equals("FAILED") ? "PROCESSING_FAILED" : null);

        for (String path : List.of(a.reviewPath(), a.postPath(), a.profilePath())) {
            assertAccess(author, path, 404);
        }
    }

    @Test
    @DisplayName("리뷰, 게시글, 프로필 응답의 accessPath는 저장된 키의 5분짜리 GET 주소로 302이고 주소와 키는 로그에 없다")
    void opensAccessPath(CapturedOutput output) throws Exception {
        UUID author = f.member();
        UUID viewer = f.member();
        Attached a = attach(author, "PUBLIC");
        String token = f.bearer(viewer);

        List<String> paths = List.of(
                f.body(f.send("GET", "/representative-reviews/" + a.review(), token, null)).get("photos").get(0).get("accessPath").asString(),
                f.body(f.send("GET", "/posts/" + a.post(), token, null)).get("photos").get(0).get("accessPath").asString(),
                f.body(f.send("GET", "/profiles/" + author, token, null)).get("photo").get("accessPath").asString());
        List<UUID> media = List.of(a.reviewMedia(), a.postMedia(), a.profileMedia());

        for (int i = 0; i < paths.size(); i++) {
            HttpResponse<String> res = f.send("GET", paths.get(i), token, null);
            assertThat(res.statusCode()).as(paths.get(i)).isEqualTo(302);
            f.assertNoStore(res);
            String location = res.headers().firstValue("Location").orElseThrow();
            assertThat(location)
                    .startsWith("https://storage.googleapis.com/test-media/media/" + media.get(i) + "?X-Goog-Algorithm=GOOG4-HMAC-SHA256&")
                    .contains("&X-Goog-Expires=300&X-Goog-SignedHeaders=host&X-Goog-Signature=");
            LogCheck.all(output).lacks("서명 값", location.substring(location.indexOf("X-Goog-Signature=") + 17))
                    .lacks("객체 키", "media/" + media.get(i));
            f.assertError(f.send("GET", paths.get(i), null, null), 401, "AUTHENTICATION_REQUIRED");
        }
    }

    /** 한 작성자의 대표 리뷰, 게시글, 프로필 사진에 이미지를 하나씩 붙인다. */
    /** 기준: design/api/README.md "오류와 재시도" (406). 본문이 없는 302는 Accept를 따지지 않는다. */
    @Test
    @DisplayName("프로필 사진은 Accept가 image/png여도 302다")
    void redirectIgnoresAccept() throws Exception {
        UUID owner = f.member();
        UUID media = p.media(owner);
        p.profilePhoto(owner, media);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + profilePath(owner, media)))
                .header("Authorization", f.bearer(f.member()))
                .header("Accept", "image/png")
                .build();

        HttpResponse<String> res = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(res.statusCode()).isEqualTo(302);
        assertThat(res.headers().firstValue("Location")).isPresent();
    }

    private Attached attach(UUID author, String recordVisibility) {
        UUID place = p.place("장소");
        UUID reviewMedia = p.media(author);
        UUID postMedia = p.media(author);
        UUID profileMedia = p.media(author);
        UUID review = UUID.randomUUID();
        p.record(author, place).visibility(recordVisibility).review(review, 1, new BigDecimal("4.0"), "리뷰", List.of(reviewMedia)).insert();
        UUID post = p.post(UUID.randomUUID(), author, place, NOW);
        jdbc.update("INSERT INTO post_photos (post_id, media_id, position) VALUES (?, ?, 1)", post, postMedia);
        p.profilePhoto(author, profileMedia);
        return new Attached(author, review, post, reviewMedia, postMedia, profileMedia);
    }

    private record Attached(UUID author, UUID review, UUID post, UUID reviewMedia, UUID postMedia, UUID profileMedia) {

        String reviewPath() {
            return "/representative-reviews/" + review + "/photos/" + reviewMedia;
        }

        String postPath() {
            return "/posts/" + post + "/photos/" + postMedia;
        }

        String profilePath() {
            return AttachedPhotoControllerTest.profilePath(author, profileMedia);
        }
    }

    private static String profilePath(UUID profile, UUID media) {
        return "/profiles/" + profile + "/photo/" + media;
    }

    private void assertAccess(UUID viewer, String path, int status) throws Exception {
        HttpResponse<String> res = f.send("GET", path, f.bearer(viewer), null);
        if (status == 404) {
            f.assertError(res, 404, "NOT_FOUND");
        } else {
            assertThat(res.statusCode()).as(path).isEqualTo(status);
        }
    }
}
