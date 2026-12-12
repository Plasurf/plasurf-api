package com.plasurf.api.post.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

/**
 * 게시글 상세와 장소 게시글 목록을 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/feed-and-posts.md "게시글 상세 조회", "장소 게시글 목록 조회", "게시글 응답 형식",
 *       openapi member/posts-and-feeds.yaml getPost, listPlacePosts, Post, PostPage,
 *       policies/product-policy.md "게시글을 볼 수 있는 사람", "삭제·차단·노출 제한"
 * 두 API는 읽기만 해서 실패한 요청 뒤 DB 확인은 따로 두지 않는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("게시글 조회 API")
class PostControllerTest {

    private static final Instant T = NOW.minus(Duration.ofHours(1));

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private SocialFixture f;
    private PlaceFixture p;
    private UUID me;
    private UUID place;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        p = new PlaceFixture(jdbc);
        p.clear(f);
        me = f.member();
        place = p.place("장소");
    }

    @AfterEach
    void tearDown() {
        p.clear(f);
    }

    private HttpResponse<String> get(UUID viewer, String path) throws Exception {
        return f.send("GET", path, f.bearer(viewer), null);
    }

    private JsonNode ok(UUID viewer, String path) throws Exception {
        HttpResponse<String> res = get(viewer, path);
        assertThat(res.statusCode()).as(path).isEqualTo(200);
        f.assertNoStore(res);
        return f.body(res);
    }

    /** 같은 시각 항목의 순서를 우연에 맡기지 않도록 크기를 정한 ID */
    private static UUID id(int n) {
        return new UUID(0x0190_0000_0000_7000L, 0x8000_0000_0000_0000L + n);
    }

    private UUID post(UUID author) {
        return p.post(UUID.randomUUID(), author, place, T);
    }

    /** 다른 회원이 읽을 수 없는 글과 그 이유. 상세와 목록이 같은 조건인지 두 API에서 같이 쓴다. */
    private Map<String, UUID> unreadablePosts() {
        Map<String, UUID> posts = new LinkedHashMap<>();
        posts.put("팔로우하지 않은 비공개 작성자", post(f.privateMember()));
        UUID author = f.member();
        UUID restrictedPost = post(author);
        p.restrictPost(restrictedPost, author, null);
        posts.put("글 노출 제한", restrictedPost);
        UUID restrictedAuthor = f.member();
        posts.put("작성자 노출 제한", post(restrictedAuthor));
        f.restrict(restrictedAuthor, null);
        UUID deletedAuthor = f.member();
        posts.put("삭제된 작성자", post(deletedAuthor));
        f.deleteProfile(deletedAuthor);
        posts.put("탈퇴 예약 작성자", post(f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC")));
        UUID blocker = f.member();
        posts.put("나를 차단한 작성자", post(blocker));
        f.block(blocker, me);
        UUID blocked = f.member();
        posts.put("내가 차단한 작성자", post(blocked));
        f.block(me, blocked);
        return posts;
    }

    @Nested
    @DisplayName("GET /posts/{postId}")
    class ById {

        @Test
        @DisplayName("다른 회원의 글은 Post의 여덟 필드로 주고 restricted는 없다. 사진은 표시 순서대로 열람 경로를 담는다")
        void shape() throws Exception {
            UUID author = f.member();
            UUID post = post(author);
            jdbc.update("UPDATE posts SET body = '본문', content_version = 3, updated_at = ? WHERE id = ?", SocialFixture.ts(NOW), post);
            UUID second = p.media(author);
            UUID first = p.media(author);
            jdbc.update("INSERT INTO post_photos (post_id, media_id, position) VALUES (?, ?, 2), (?, ?, 1)", post, second, post, first);

            JsonNode body = ok(me, "/posts/" + post);

            assertThat(body.propertyNames()).containsExactlyInAnyOrder("id", "place", "author", "text", "photos", "createdAt", "updatedAt",
                    "version");
            assertThat(body.get("id").asString()).isEqualTo(post.toString());
            assertThat(body.get("place").get("id").asString()).isEqualTo(place.toString());
            assertThat(body.get("place").get("viewer").get("savedByMe").asBoolean()).isFalse();
            assertThat(body.get("author").get("id").asString()).isEqualTo(author.toString());
            assertThat(body.get("text").asString()).isEqualTo("본문");
            assertThat(body.get("createdAt").asString()).isEqualTo(T.toString());
            assertThat(body.get("updatedAt").asString()).isEqualTo(NOW.toString());
            assertThat(body.get("version").asString()).isEqualTo("3");
            assertThat(body.get("photos").size()).isEqualTo(2);
            assertThat(body.get("photos").get(0).get("accessPath").asString()).isEqualTo("/posts/" + post + "/photos/" + first);
            assertThat(body.get("photos").get(1).get("id").asString()).isEqualTo(second.toString());
        }

        @Test
        @DisplayName("비공개 작성자의 글은 팔로워에게, 노출 제한이 끝난 글은 다시 다른 회원에게 보인다")
        void readable() throws Exception {
            UUID followedPrivate = f.privateMember();
            f.follow(me, followedPrivate, false);
            UUID author = f.member();
            UUID released = post(author);
            p.restrictPost(released, author, NOW.minus(Duration.ofDays(1)));

            for (UUID post : List.of(post(followedPrivate), released)) {
                assertThat(ok(me, "/posts/" + post).get("id").asString()).isEqualTo(post.toString());
            }
        }

        @Test
        @DisplayName("없거나 숨겨진 글(비공개, 노출 제한, 숨긴 작성자, 어느 방향이든 차단)은 404다")
        void unreadable() throws Exception {
            Map<String, UUID> posts = unreadablePosts();
            posts.put("없는 글", UUID.randomUUID());

            for (UUID post : posts.values()) {
                f.assertError(get(me, "/posts/" + post), 404, "NOT_FOUND");
            }
        }

        @Test
        @DisplayName("작성자는 비공개 프로필이어도, 글이나 프로필이 제한돼도 자기 글을 읽고, restricted는 그 글에 걸린 제한만 알린다")
        void own() throws Exception {
            UUID author = f.privateMember();
            UUID plain = post(author);
            UUID restricted = post(author);
            p.restrictPost(restricted, author, null);
            UUID released = post(author);
            p.restrictPost(released, author, NOW.minus(Duration.ofDays(1)));

            assertThat(ok(author, "/posts/" + plain).get("restricted").booleanValue()).isFalse();
            assertThat(ok(author, "/posts/" + restricted).get("restricted").booleanValue()).isTrue();
            assertThat(ok(author, "/posts/" + released).get("restricted").booleanValue()).isFalse();

            f.restrict(author, null);
            assertThat(ok(author, "/posts/" + plain).get("restricted").booleanValue()).isFalse();
        }

        @Test
        @DisplayName("토큰이 없으면 401, ID 형식이 틀리면 400이다")
        void errors() throws Exception {
            f.assertError(f.send("GET", "/posts/" + post(f.member()), null, null), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(get(me, "/posts/xyz"), 400, "VALIDATION_FAILED");
        }
    }

    @Nested
    @DisplayName("GET /places/{placeId}/posts")
    class ByPlace {

        private String path() {
            return "/places/" + place + "/posts";
        }

        private static List<String> ids(JsonNode page) {
            return page.get("items").valueStream().map(item -> item.get("id").asString()).toList();
        }

        private static List<String> strings(UUID... ids) {
            return List.of(ids).stream().map(UUID::toString).toList();
        }

        @Test
        @DisplayName("이 장소의 읽을 수 있는 글만 작성 시각, 같으면 ID 내림차순으로 준다. 수정 시각은 순서에 쓰지 않는다")
        void readableInOrder() throws Exception {
            unreadablePosts();
            UUID stranger = f.member();
            UUID older = p.post(id(9), stranger, place, T.minusSeconds(60));
            jdbc.update("UPDATE posts SET updated_at = ? WHERE id = ?", SocialFixture.ts(NOW), older);
            UUID low = p.post(id(1), stranger, place, T);
            UUID high = p.post(id(2), f.member(), place, T);
            p.post(id(3), stranger, p.place("다른 곳"), T);

            JsonNode page = ok(me, path());

            assertThat(page.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
            assertThat(ids(page)).isEqualTo(strings(high, low, older));
            assertThat(page.get("nextCursor").isNull()).isTrue();
            assertThat(page.get("items").get(0).get("place").get("id").asString()).isEqualTo(place.toString());
        }

        @Test
        @DisplayName("내 글은 제한돼도 목록에 나오고 restricted를 담는다. 다른 회원의 글에는 restricted가 없다")
        void ownRestricted() throws Exception {
            p.post(id(1), f.member(), place, T);
            p.post(id(2), me, place, T);
            p.restrictPost(p.post(id(3), me, place, T), me, null);

            JsonNode items = ok(me, path()).get("items");

            assertThat(items.size()).isEqualTo(3);
            assertThat(items.get(0).get("restricted").booleanValue()).isTrue();
            assertThat(items.get(1).get("restricted").booleanValue()).isFalse();
            assertThat(items.get(2).has("restricted")).isFalse();
        }

        @Test
        @DisplayName("커서로 이어 받으면 같은 작성 시각이 페이지 경계에 걸쳐도 빠지거나 겹치지 않는다")
        void pages() throws Exception {
            UUID author = f.member();
            UUID older = p.post(id(9), author, place, T.minusSeconds(1));
            UUID[] sameTime = {p.post(id(1), author, place, T), p.post(id(2), author, place, T), p.post(id(3), author, place, T)};

            List<String> seen = f.allItems(me, path(), 2).stream().map(item -> item.get("id").asString()).toList();

            assertThat(seen).isEqualTo(strings(sameTime[2], sameTime[1], sameTime[0], older));
        }

        @Test
        @DisplayName("다음 페이지에도 지금의 열람 조건을 적용하고, 다른 장소나 다른 프로필의 커서는 400 INVALID_CURSOR다")
        void cursorScope() throws Exception {
            UUID author = f.member();
            p.post(id(2), author, place, T);
            UUID laterBlocked = f.member();
            p.post(id(1), laterBlocked, place, T);
            String cursor = ok(me, path() + "?limit=1").get("nextCursor").asString();

            f.assertError(get(me, "/places/" + p.place("다른 곳") + "/posts?cursor=" + cursor), 400, "INVALID_CURSOR");
            f.assertError(get(author, path() + "?cursor=" + cursor), 400, "INVALID_CURSOR");
            f.block(laterBlocked, me);
            assertThat(ids(ok(me, path() + "?cursor=" + cursor))).isEmpty();
        }

        @Test
        @DisplayName("폐업 장소도 200으로 글을 주고, 글이 없으면 빈 목록이다")
        void closedPlace() throws Exception {
            UUID closed = p.place("폐업", "CLOSED");
            UUID post = p.post(id(1), f.member(), closed, T);

            assertThat(ids(ok(me, "/places/" + closed + "/posts"))).isEqualTo(strings(post));
            assertThat(ids(ok(me, path()))).isEmpty();
        }

        @Test
        @DisplayName("오류와 검사 순서: 401 → limit → cursor → 장소 404. 같은 쿼리를 여러 번 보내거나 빈 값이면 400이다")
        void errors() throws Exception {
            String unknown = "/places/" + UUID.randomUUID() + "/posts";
            f.assertError(f.send("GET", unknown + "?limit=0&cursor=bad", null, null), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(get(me, unknown + "?limit=0&cursor=bad"), 400, "VALIDATION_FAILED");
            f.assertError(get(me, unknown + "?cursor=bad"), 400, "INVALID_CURSOR");
            f.assertError(get(me, unknown), 404, "NOT_FOUND");
            for (String query : List.of("limit=", "limit=101", "limit=1&limit=1", "cursor=a&cursor=a")) {
                f.assertError(get(me, path() + "?" + query), 400, "VALIDATION_FAILED");
            }
            f.assertError(get(me, path() + "?cursor="), 400, "INVALID_CURSOR");
            f.assertError(get(me, "/places/xyz/posts"), 400, "VALIDATION_FAILED");
        }
    }
}
