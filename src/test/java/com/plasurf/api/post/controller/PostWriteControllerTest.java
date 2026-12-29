package com.plasurf.api.post.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.post.entity.PostDraft;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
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
 * 게시글 작성, 수정, 삭제를 실제 DB와 HTTP로 확인한다. 실패한 요청은 응답과 함께 DB 전체(글, 사진 연결, 작성 키, 이미지, 삭제 작업)가
 * 그대로인지 본다(unchanged).
 * 기준: plasurf-docs design/api/feed-and-posts.md "장소 게시글 작성", "게시글 수정", "게시글 삭제", "게시글 응답 형식",
 *       design/api/README.md "오류와 재시도", openapi member/posts-and-feeds.yaml createPlacePost, updatePost, deletePost,
 *       design/data-model.md posts, post_photos, post_creation_keys, media
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("게시글 쓰기 API")
class PostWriteControllerTest {

    private static final Instant T = NOW.minus(Duration.ofHours(1));

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    FixedTestClock.Adjustable clock;

    private final HttpClient http = HttpClient.newHttpClient();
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
        clock.reset();
        p.clear(f);
    }

    // ---- 요청과 DB 조회

    private HttpResponse<String> create(String key, String body) throws Exception {
        return create(me, place, key, body);
    }

    private HttpResponse<String> create(UUID author, UUID target, String key, String body) throws Exception {
        return request("POST", "/places/" + target + "/posts", f.bearer(author), "application/json", body, key == null ? List.of() : List.of(key));
    }

    /** @param keys Idempotency-Key 헤더 값. 여러 개면 헤더를 여러 번 보낸다 */
    private HttpResponse<String> request(String method, String path, String authorization, String contentType, String body, List<String> keys)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        keys.forEach(key -> builder.header("Idempotency-Key", key));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patch(UUID post, String body) throws Exception {
        return f.send("PATCH", "/posts/" + post, f.bearer(me), body);
    }

    private HttpResponse<String> delete(UUID post) throws Exception {
        return f.send("DELETE", "/posts/" + post, f.bearer(me), null);
    }

    private JsonNode expect(HttpResponse<String> res, int status) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        f.assertNoStore(res);
        return f.body(res);
    }

    /** 새 글을 만들고 ID를 돌려준다. */
    private UUID created(String key, String body) throws Exception {
        return UUID.fromString(expect(create(key, body), 201).get("id").asString());
    }

    private static String json(String text, UUID... photos) {
        return "{\"text\":" + (text == null ? "null" : "\"" + text + "\"") + ",\"photoIds\":" + ids(photos) + "}";
    }

    private static String ids(UUID... photos) {
        return "[" + String.join(",", List.of(photos).stream().map(id -> "\"" + id + "\"").toList()) + "]";
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private Map<String, Object> row(UUID post) {
        return jdbc.queryForMap("SELECT * FROM posts WHERE id = ?", post);
    }

    private List<UUID> photos(UUID post) {
        return jdbc.queryForList("SELECT media_id FROM post_photos WHERE post_id = ? ORDER BY position", UUID.class, post);
    }

    private static Instant at(Object timestamp) {
        return ((Timestamp) timestamp).toInstant();
    }

    /** 쓰기가 건드리는 테이블 전체의 내용 */
    private List<String> snapshot() {
        List<String> rows = new ArrayList<>();
        for (String table : List.of("posts", "post_photos", "post_creation_keys", "media", "media_deletion_jobs", "profile_places")) {
            rows.addAll(jdbc.queryForList("SELECT '" + table + " ' || t::text FROM " + table + " t ORDER BY 1", String.class));
        }
        return rows;
    }

    private void unchanged(HttpResponse<String> res, int status, String code, List<String> before) {
        f.assertError(res, status, code);
        assertThat(snapshot()).as("실패한 요청은 DB를 바꾸지 않는다").isEqualTo(before);
    }

    @Nested
    @DisplayName("작성")
    class Create {

        @Test
        @DisplayName("글, 사진 순서, 작성 키를 함께 저장하고 201로 작성자 응답을 돌려준다")
        void createsPost() throws Exception {
            UUID a = p.media(me);
            UUID b = p.media(me);

            JsonNode body = expect(create("key-1", json("  첫 글\\n둘째 줄 ", b, a)), 201);

            UUID id = UUID.fromString(body.get("id").asString());
            assertThat(body.get("text").asString()).isEqualTo("첫 글\n둘째 줄");
            assertThat(body.get("place").get("id").asString()).isEqualTo(place.toString());
            assertThat(body.get("author").get("id").asString()).isEqualTo(me.toString());
            assertThat(body.get("photos").values().stream().map(photo -> photo.get("accessPath").asString()))
                    .containsExactly("/posts/" + id + "/photos/" + b, "/posts/" + id + "/photos/" + a);
            assertThat(body.get("version").asString()).isEqualTo("1");
            assertThat(body.get("restricted").asBoolean()).isFalse();
            assertThat(body.get("createdAt").asString()).isEqualTo(NOW.toString()).isEqualTo(body.get("updatedAt").asString());
            assertThat(id.version()).isEqualTo(7);
            assertThat(photos(id)).containsExactly(b, a);
            assertThat(p.mediaRow(a).get("unattached_expires_at")).as("연결한 이미지는 미첨부 정리 대상이 아니다").isNull();
            Map<String, Object> key = jdbc.queryForMap("SELECT * FROM post_creation_keys");
            assertThat(key.get("profile_id")).isEqualTo(me);
            assertThat(key.get("key")).isEqualTo("key-1");
            assertThat(key.get("post_id")).isEqualTo(id);
            assertThat(at(key.get("expires_at"))).isEqualTo(NOW.plus(Duration.ofHours(24)));
        }

        @Test
        @DisplayName("폐업 장소에도, 본문이나 사진 하나만으로도, 같은 장소에 여러 번도 쓸 수 있다")
        void createsMinimalPosts() throws Exception {
            UUID closed = p.place("폐업", "CLOSED");

            assertThat(expect(create(me, closed, "k1", "{\"text\":\"본문만\"}"), 201).get("photos").isEmpty()).isTrue();
            assertThat(expect(create(me, closed, "k2", "{\"photoIds\":" + ids(p.media(me)) + "}"), 201).get("text").isNull()).isTrue();
            assertThat(expect(create(me, closed, "k3", "{\"text\":\"본문만\",\"memo\":\"정하지 않은 필드\"}"), 201).has("memo")).isFalse();
            assertThat(count("posts")).isEqualTo(3);
        }

        @Test
        @DisplayName("본문은 정규화한 코드 포인트로 2,000자, 사진은 10장, 키는 255자까지 받는다")
        void acceptsLimits() throws Exception {
            UUID[] ten = IntStream.range(0, 10).mapToObj(i -> p.media(me)).toArray(UUID[]::new);

            // NFD 한글(코드 포인트 2개)은 NFC로 하나가 되고, 보충 평면 문자는 하나로 센다.
            JsonNode body = expect(create("k".repeat(255), json(" " + "가".repeat(1999) + "😀 ", ten)), 201);

            assertThat(body.get("text").asString()).isEqualTo("가".repeat(1999) + "😀");
            assertThat(body.get("photos").size()).isEqualTo(10);
        }

        @Test
        @DisplayName("작성 키가 없거나, 비었거나, 256자거나, 두 번 보내면 400 VALIDATION_FAILED다")
        void rejectsKey() throws Exception {
            List<String> before = snapshot();
            String path = "/places/" + place + "/posts";

            for (List<String> keys : List.of(List.<String>of(), List.of(""), List.of("k".repeat(256)), List.of("a", "b"))) {
                unchanged(request("POST", path, f.bearer(me), "application/json", json("글"), keys), 400, "VALIDATION_FAILED", before);
            }
        }

        @Test
        @DisplayName("본문 형식이나 값 범위가 틀리면 400 VALIDATION_FAILED, JSON 형식이 아니면 415다")
        void rejectsBody() throws Exception {
            UUID a = p.media(me);
            // 모두 붙일 수 있는 이미지여야 개수 때문에 거절됐다는 것을 확인할 수 있다.
            UUID[] eleven = IntStream.range(0, 11).mapToObj(i -> p.media(me)).toArray(UUID[]::new);
            List<String> before = snapshot();

            for (String body : List.of("", "x", "[]", "null", "{\"text\":1}", "{\"photoIds\":null}", "{\"photoIds\":\"x\"}", "{\"photoIds\":[1]}",
                    "{\"photoIds\":[\"1-1-1-1-1\"]}", json("글", a, a), json("글", eleven), json("가".repeat(2001)), json("a\\u0000"),
                    json("\\ud83d"))) {
                unchanged(create("key", body), 400, "VALIDATION_FAILED", before);
            }
            unchanged(request("POST", "/places/" + place + "/posts", f.bearer(me), "text/plain", json("글"), List.of("key")), 415,
                    "UNSUPPORTED_MEDIA_TYPE", before);
        }

        @Test
        @DisplayName("빈 글은 400 POST_EMPTY이고 키를 쓰지 않아, 같은 키로 고쳐 다시 보낼 수 있다")
        void rejectsEmpty() throws Exception {
            List<String> before = snapshot();

            for (String body : List.of("{}", "{\"text\":null}", "{\"text\":\" \\t\\n\"}", json("", new UUID[0]))) {
                unchanged(create("key", body), 400, "POST_EMPTY", before);
            }

            created("key", json("고친 글"));
        }

        @Test
        @DisplayName("없는, 남의, 실패한 이미지는 400, 준비 중이거나 삭제 중이거나 미첨부 기한이 지난 이미지는 409 MEDIA_NOT_READY이고 아무것도 남기지 않는다")
        void rejectsPhotos() throws Exception {
            UUID ok = p.media(me);
            UUID others = p.media(f.member());
            UUID failed = p.media(me, "FAILED", null);
            UUID pending = p.media(me, "PENDING", null);
            UUID deleting = p.media(me, "DELETING", null);
            UUID expired = p.media(me, "READY", NOW);
            List<String> before = snapshot();

            for (UUID bad : List.of(UUID.randomUUID(), others, failed)) {
                unchanged(create("key", json("글", ok, bad)), 400, "VALIDATION_FAILED", before);
            }
            for (UUID notReady : List.of(pending, deleting, expired)) {
                unchanged(create("key", json("글", ok, notReady)), 409, "MEDIA_NOT_READY", before);
            }
        }

        /** 기준: feed-and-posts.md "게시글 응답 형식"의 작성 검사 순서. 앞 단계와 뒤 단계가 함께 틀린 요청을 보낸다. */
        @Test
        @DisplayName("검사 순서는 401 → 헤더와 본문 400 → 장소 404 → 같은 키의 결과 409 → POST_EMPTY → 이미지다")
        void checksInOrder() throws Exception {
            UUID missing = UUID.randomUUID();
            created("used", json("원래"));
            List<String> before = snapshot();

            unchanged(request("POST", "/places/" + missing + "/posts", null, "application/json", "x", List.of()), 401, "AUTHENTICATION_REQUIRED", before);
            unchanged(create(me, missing, null, json("글")), 400, "VALIDATION_FAILED", before);
            unchanged(create(me, missing, "used", "x"), 400, "VALIDATION_FAILED", before);
            unchanged(create(me, missing, "used", "{}"), 404, "NOT_FOUND", before);
            unchanged(create("used", "{}"), 409, "IDEMPOTENCY_KEY_CONFLICT", before);
            unchanged(create("used", json("글", missing)), 409, "IDEMPOTENCY_KEY_CONFLICT", before);
        }
    }

    @Nested
    @DisplayName("작성 재시도")
    class Retry {

        @Test
        @DisplayName("같은 키, 장소, 내용이면 새 글 없이 200으로 처음 만든 글을 돌려준다. 정규화한 본문이 같으면 같은 내용이다")
        void returnsFirstPost() throws Exception {
            UUID a = p.media(me);
            UUID id = created("key", json("가", a));
            List<String> before = snapshot();

            JsonNode again = expect(create("key", json(" 가\\n", a)), 200);

            assertThat(again.get("id").asString()).isEqualTo(id.toString());
            assertThat(snapshot()).isEqualTo(before);
        }

        @Test
        @DisplayName("만든 글을 수정한 뒤의 재시도는 200으로 현재 글을 돌려준다(처음 요청과 비교한다)")
        void returnsCurrentPostAfterEdit() throws Exception {
            UUID id = created("key", json("처음"));
            expect(patch(id, "{\"text\":\"수정\"}"), 200);

            JsonNode again = expect(create("key", json("처음")), 200);

            assertThat(again.get("text").asString()).isEqualTo("수정");
            assertThat(again.get("version").asString()).isEqualTo("2");
        }

        @Test
        @DisplayName("같은 키에 장소, 본문, 사진, 사진 순서 중 하나라도 다르면 409 IDEMPOTENCY_KEY_CONFLICT다")
        void conflictsOnDifferentRequest() throws Exception {
            UUID a = p.media(me);
            UUID b = p.media(me);
            UUID other = p.place("다른 장소");
            created("key", json("글", a, b));
            List<String> before = snapshot();

            unchanged(create(me, other, "key", json("글", a, b)), 409, "IDEMPOTENCY_KEY_CONFLICT", before);
            for (String body : List.of(json("다른 글", a, b), json("글", b, a), json("글", a), json("글"))) {
                unchanged(create("key", body), 409, "IDEMPOTENCY_KEY_CONFLICT", before);
            }
        }

        @Test
        @DisplayName("만든 글을 지운 뒤의 재시도는 409 IDEMPOTENCY_RESULT_GONE이고 새 글을 만들지 않는다. 다른 내용이면 그때도 KEY_CONFLICT다")
        void goneAfterDelete() throws Exception {
            assertThat(delete(created("key", json("글"))).statusCode()).isEqualTo(204);
            List<String> before = snapshot();

            unchanged(create("key", json("글")), 409, "IDEMPOTENCY_RESULT_GONE", before);
            unchanged(create("key", json("다른 글")), 409, "IDEMPOTENCY_KEY_CONFLICT", before);
        }

        @Test
        @DisplayName("키는 프로필마다 따로다. 다른 회원이 같은 키를 쓰면 새 글이다")
        void keyBelongsToProfile() throws Exception {
            UUID mine = created("key", json("글"));

            JsonNode other = expect(create(f.member(), place, "key", json("글")), 201);

            assertThat(other.get("id").asString()).isNotEqualTo(mine.toString());
            assertThat(count("post_creation_keys")).isEqualTo(2);
        }

        /**
         * 만료 시각은 작성 24시간 뒤다. 바로 앞은 재시도, 정각부터는 새 키로 본다.
         * 만료가 NOW 1분 뒤가 되게 쓰는 이유: 테스트 토큰은 NOW부터 5분만 유효해, NOW에 쓰면 키보다 토큰이 먼저 끝난다.
         */
        @Test
        @DisplayName("24시간이 되기 직전까지는 재시도이고, 24시간이 되면 내용이 달라도 새 글을 만들고 키 행을 바꾼다")
        void expiredKeyIsNew() throws Exception {
            Instant expiry = NOW.plusSeconds(60);
            clock.set(expiry.minus(Duration.ofHours(24)));
            UUID first = created("key", json("글"));
            clock.set(expiry.minusMillis(1));
            expect(create("key", json("글")), 200);
            clock.set(expiry);

            UUID second = created("key", json("새 글"));

            assertThat(second).isNotEqualTo(first);
            assertThat(count("posts")).isEqualTo(2);
            Map<String, Object> key = jdbc.queryForMap("SELECT * FROM post_creation_keys");
            assertThat(key.get("post_id")).isEqualTo(second);
            assertThat(at(key.get("expires_at"))).isEqualTo(expiry.plus(Duration.ofHours(24)));
            expect(create("key", json("새 글")), 200);
        }
    }

    @Nested
    @DisplayName("수정")
    class Update {

        private UUID a;
        private UUID b;
        private UUID post;

        /** 본문 "원래", 사진 a와 b, 한 시간 전에 쓴 버전 1의 글 */
        @BeforeEach
        void writePost() throws Exception {
            a = p.media(me);
            b = p.media(me);
            clock.set(T);
            post = created("key", json("원래", a, b));
            clock.reset();
        }

        @Test
        @DisplayName("보낸 필드만 바꾸고 버전을 한 번 올린다. 작성 시각은 그대로고 수정 시각은 지금이다")
        void changesSentFields() throws Exception {
            JsonNode text = expect(patch(post, "{\"text\":\" 바꿈 \"}"), 200);

            assertThat(text.get("text").asString()).isEqualTo("바꿈");
            assertThat(text.get("version").asString()).isEqualTo("2");
            assertThat(text.get("createdAt").asString()).isEqualTo(T.toString());
            assertThat(text.get("updatedAt").asString()).isEqualTo(NOW.toString());
            assertThat(text.get("restricted").asBoolean()).isFalse();
            assertThat(photos(post)).containsExactly(a, b);

            JsonNode order = expect(patch(post, "{\"photoIds\":" + ids(b, a) + "}"), 200);

            assertThat(order.get("text").asString()).isEqualTo("바꿈");
            assertThat(order.get("version").asString()).isEqualTo("3");
            assertThat(photos(post)).containsExactly(b, a);
            assertThat(p.deletionJobs()).isEmpty();
        }

        @Test
        @DisplayName("사진을 바꾸면 순서까지 교체하고, 빠진 이미지만 삭제 작업에 올린다")
        void replacesPhotos() throws Exception {
            UUID c = p.media(me);

            expect(patch(post, json("바꿈", c, a)), 200);

            assertThat(photos(post)).containsExactly(c, a);
            assertThat(row(post).get("content_version")).as("본문과 사진을 함께 바꿔도 한 번").isEqualTo(2L);
            assertThat(p.mediaRow(b).get("status")).isEqualTo("DELETING");
            assertThat(p.mediaRow(a).get("status")).isEqualTo("READY");
            assertThat(p.mediaRow(c).get("unattached_expires_at")).isNull();
            assertThat(p.deletionJobs()).singleElement().satisfies(job -> assertThat(job).containsEntry("bucket_code", "media")
                    .containsEntry("object_key", "media/" + b));
        }

        @Test
        @DisplayName("text: null은 본문을 지우고 photoIds: []는 사진을 모두 뺀다")
        void clearsFields() throws Exception {
            assertThat(expect(patch(post, "{\"text\":null}"), 200).get("text").isNull()).isTrue();
            assertThat(row(post).get("body")).isNull();

            assertThat(expect(patch(post, "{\"text\":\"본문만\",\"photoIds\":[]}"), 200).get("photos").isEmpty()).isTrue();
            assertThat(photos(post)).isEmpty();
        }

        @Test
        @DisplayName("정리한 값이 지금과 같으면 200이고 버전, 수정 시각을 포함해 아무것도 바꾸지 않는다")
        void sameContentChangesNothing() throws Exception {
            List<String> before = snapshot();

            for (String body : List.of("{\"text\":\" 원래\\n\"}", "{\"photoIds\":" + ids(a, b) + "}", json("원래", a, b))) {
                assertThat(expect(patch(post, body), 200).get("version").asString()).isEqualTo("1");
            }

            assertThat(snapshot()).isEqualTo(before);
        }

        @Test
        @DisplayName("빈 객체, 장소와 정하지 않은 필드, photoIds: null, 범위를 넘는 값은 400 VALIDATION_FAILED이고 글은 그대로다")
        void rejectsBody() throws Exception {
            List<String> before = snapshot();

            for (String body : List.of("", "{}", "[]", "{\"placeId\":\"" + place + "\"}", "{\"text\":\"글\",\"place\":null}", "{\"text\":\"글\",\"x\":1}",
                    "{\"photoIds\":null}", "{\"text\":false}", json("가".repeat(2001)), json("글", a, a))) {
                unchanged(patch(post, body), 400, "VALIDATION_FAILED", before);
            }
        }

        @Test
        @DisplayName("수정 결과가 비면 400 POST_EMPTY이고 글은 그대로다")
        void rejectsEmptyResult() throws Exception {
            List<String> before = snapshot();
            unchanged(patch(post, json("  ", new UUID[0])), 400, "POST_EMPTY", before);

            expect(patch(post, "{\"photoIds\":[]}"), 200);
            before = snapshot();
            unchanged(patch(post, "{\"text\":null}"), 400, "POST_EMPTY", before);
        }

        @Test
        @DisplayName("새로 붙일 이미지가 없거나 남의 것이면 400, 준비 중이면 409 MEDIA_NOT_READY이고 함께 보낸 본문도 반영하지 않는다")
        void rejectsPhotos() throws Exception {
            UUID others = p.media(f.member());
            UUID pending = p.media(me, "PENDING", null);
            List<String> before = snapshot();

            unchanged(patch(post, json("바꿈", a, UUID.randomUUID())), 400, "VALIDATION_FAILED", before);
            unchanged(patch(post, json("바꿈", a, others)), 400, "VALIDATION_FAILED", before);
            unchanged(patch(post, json("바꿈", a, pending)), 409, "MEDIA_NOT_READY", before);
        }
    }

    @Nested
    @DisplayName("삭제")
    class Delete {

        @Test
        @DisplayName("204이고 글과 사진 연결을 지운다. 어디에도 연결이 없는 이미지만 삭제 작업에 올리고 작성 키는 남긴다")
        void deletesPost() throws Exception {
            UUID only = p.media(me);
            UUID inProfile = p.media(me);
            UUID inReview = p.media(me);
            UUID inOtherPost = p.media(me);
            UUID post = created("key", json("글", only, inProfile, inReview, inOtherPost));
            UUID other = created("key-2", json("다른 글", inOtherPost));
            p.profilePhoto(me, inProfile);
            p.record(me, place).review(UUID.randomUUID(), 1, null, "리뷰", List.of(inReview)).insert();

            HttpResponse<String> res = delete(post);

            assertThat(res.statusCode()).isEqualTo(204);
            assertThat(res.body()).isEmpty();
            f.assertNoStore(res);
            assertThat(jdbc.queryForList("SELECT id FROM posts", UUID.class)).containsExactly(other);
            assertThat(photos(post)).isEmpty();
            assertThat(p.mediaRow(only).get("status")).isEqualTo("DELETING");
            for (UUID used : List.of(inProfile, inReview, inOtherPost)) {
                assertThat(p.mediaRow(used).get("status")).isEqualTo("READY");
            }
            assertThat(p.deletionJobs()).singleElement().satisfies(job -> {
                assertThat(job.get("bucket_code")).isEqualTo("media");
                assertThat(job.get("object_key")).isEqualTo("media/" + only);
                assertThat(job.get("owner_profile_id")).isEqualTo(me);
                assertThat(job.get("status")).isEqualTo("QUEUED");
            });
            assertThat(count("post_creation_keys")).isEqualTo(2);
            f.assertError(f.send("GET", "/posts/" + post, f.bearer(me), null), 404, "NOT_FOUND");
            f.assertError(delete(post), 404, "NOT_FOUND");
        }

        @Test
        @DisplayName("진행 중인 노출 제한을 끝내고 90일 보관한다. 다른 글의 제한은 그대로다")
        void endsRestriction() throws Exception {
            UUID post = p.post(UUID.randomUUID(), me, place, T);
            UUID other = p.post(UUID.randomUUID(), me, place, T);
            p.restrictPost(post, me, null);
            p.restrictPost(other, me, null);

            assertThat(delete(post).statusCode()).isEqualTo(204);

            assertThat(f.restrictionStates(post)).containsExactly("ENDED");
            assertThat(f.restrictionStates(other)).containsExactly("ACTIVE");
        }

        /** 제한을 끝낸 뒤에 하는 파일 삭제 작업 등록을 제약으로 실패시킨다. */
        @Test
        @DisplayName("삭제가 실패해 롤백되면 제한도 진행 중으로 남는다")
        void keepsRestrictionOnRollback() throws Exception {
            UUID post = created("key", json("글", p.media(me)));
            p.restrictPost(post, me, null);
            JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
            owner.execute("ALTER TABLE media_deletion_jobs ADD CONSTRAINT test_failure CHECK (false) NOT VALID");
            try {
                assertThat(delete(post).statusCode()).isEqualTo(500);
            } finally {
                owner.execute("ALTER TABLE media_deletion_jobs DROP CONSTRAINT test_failure");
            }

            assertThat(count("posts")).isEqualTo(1);
            assertThat(f.restrictionStates(post)).containsExactly("ACTIVE");
        }
    }

    /** 기준: feed-and-posts.md "게시글 응답 형식"(못 읽으면 404, 읽지만 작성자가 아니면 403, 작성자는 제한된 자기 글도 수정과 삭제) */
    @Nested
    @DisplayName("수정과 삭제 권한")
    class Permission {

        private void bothUnchanged(UUID post, int status, String code) throws Exception {
            List<String> before = snapshot();
            // 뒤 단계(빈 결과)도 함께 틀리게 보내 권한을 먼저 보는지 확인한다.
            unchanged(patch(post, json(null, new UUID[0])), status, code, before);
            unchanged(patch(post, "{\"text\":\"바꾸면 안 됨\"}"), status, code, before);
            unchanged(delete(post), status, code, before);
        }

        @Test
        @DisplayName("읽을 수 있는 남의 글은 403 FORBIDDEN이다")
        void forbidsOthersPost() throws Exception {
            UUID author = f.privateMember();
            f.follow(me, author, false);

            bothUnchanged(p.post(UUID.randomUUID(), f.member(), place, T), 403, "FORBIDDEN");
            bothUnchanged(p.post(UUID.randomUUID(), author, place, T), 403, "FORBIDDEN");
        }

        @Test
        @DisplayName("없는 글, 비공개 작성자의 글, 노출 제한된 남의 글, 나를 차단한 작성자의 글은 404 NOT_FOUND다")
        void hidesUnreadablePost() throws Exception {
            UUID author = f.member();
            UUID restricted = p.post(UUID.randomUUID(), author, place, T);
            p.restrictPost(restricted, author, null);
            UUID blocker = f.member();
            f.block(blocker, me);

            for (UUID post : List.of(UUID.randomUUID(), p.post(UUID.randomUUID(), f.privateMember(), place, T), restricted,
                    p.post(UUID.randomUUID(), blocker, place, T))) {
                bothUnchanged(post, 404, "NOT_FOUND");
            }
        }

        @Test
        @DisplayName("수정은 본문 형식(400)을 게시글(404)보다 먼저 보고, 인증이 없으면 둘 다 401이다")
        void checksInOrder() throws Exception {
            UUID missing = UUID.randomUUID();

            f.assertError(patch(missing, "{}"), 400, "VALIDATION_FAILED");
            f.assertError(f.send("PATCH", "/posts/" + missing, null, "{}"), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(f.send("DELETE", "/posts/" + missing, null, null), 401, "AUTHENTICATION_REQUIRED");
        }

        @Test
        @DisplayName("작성자는 노출 제한된 자기 글도 고치고 지울 수 있다. 수정해도 제한은 그대로다")
        void authorEditsRestrictedPost() throws Exception {
            UUID post = created("key", json("글"));
            p.restrictPost(post, me, null);

            assertThat(expect(create("key", json("글")), 200).get("restricted").asBoolean()).isTrue();
            assertThat(expect(patch(post, "{\"text\":\"고침\"}"), 200).get("restricted").asBoolean()).isTrue();
            assertThat(delete(post).statusCode()).isEqualTo(204);
            assertThat(count("posts")).isZero();
        }
    }

    @Nested
    @DisplayName("동시 요청과 잠금")
    class Concurrency {

        private static final String ACCOUNT_LOCK = "SELECT a.id FROM accounts a JOIN profiles p ON p.account_id = a.id WHERE p.id = ? FOR UPDATE OF a";

        /** 가설: 키 확인과 글 생성이 한 트랜잭션에서 줄을 서지 않으면 같은 키의 동시 요청이 글을 여러 개 만들거나 PK 오류(500)가 난다. */
        @Test
        @DisplayName("같은 키로 8건이 동시에 오면 글은 하나고, 하나만 201, 나머지는 같은 글로 200이다")
        void sameKeyCreatesOnePost() throws Exception {
            UUID photo = p.media(me);
            List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                calls.add(() -> create("key", json("글", photo)));
            }

            List<HttpResponse<String>> responses = concurrently(calls);

            assertThat(responses.stream().map(HttpResponse::statusCode)).containsOnly(200, 201).filteredOn(s -> s == 201).hasSize(1);
            assertThat(responses.stream().map(res -> f.body(res).get("id").asString()).distinct()).hasSize(1);
            assertThat(count("posts")).isEqualTo(1);
            assertThat(count("post_creation_keys")).isEqualTo(1);
        }

        /**
         * 계정 잠금이 없어도 키 행(PK)만으로 줄을 서는지 본다. 다른 트랜잭션이 같은 키를 넣고 커밋하지 않은 동안 요청은 기다리고, 커밋하면 그 결과
         * (글이 없으니 RESULT_GONE)로 답해야 한다.
         */
        @Test
        @DisplayName("같은 키를 넣은 트랜잭션이 커밋할 때까지 기다렸다가 그 결과로 응답한다")
        void waitsForKeyRow() throws Exception {
            byte[] digest = new PostDraft("글", List.of()).digest(place);

            HttpResponse<String> res = whileHolding("INSERT INTO post_creation_keys (profile_id, key, request_digest, post_id, expires_at) "
                    + "VALUES (?, 'key', ?, uuidv7(), ?)", List.of(me, digest, NOW.plusSeconds(60).atOffset(ZoneOffset.UTC)),
                    () -> create("key", json("글")), null);

            f.assertError(res, 409, "IDEMPOTENCY_RESULT_GONE");
            assertThat(count("posts")).isZero();
        }

        @Test
        @DisplayName("같은 글을 동시에 8번 고치면 모두 200이고 버전이 하나도 빠지지 않는다")
        void concurrentUpdates() throws Exception {
            UUID post = created("key", json("글"));
            List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String body = "{\"text\":\"수정 " + i + "\"}";
                calls.add(() -> patch(post, body));
            }

            assertThat(concurrently(calls).stream().map(HttpResponse::statusCode)).containsOnly(200);
            assertThat(row(post).get("content_version")).isEqualTo(9L);
        }

        /** 가설: 두 요청이 줄을 서지 않으면 서로의 연결을 보고 둘 다 이미지를 정리하지 않는다. */
        @Test
        @DisplayName("한 이미지를 쓰는 두 글을 동시에 지워도 이미지는 한 번만 삭제 작업에 오른다")
        void concurrentDeletesReleaseOnce() throws Exception {
            UUID photo = p.media(me);
            UUID first = created("k1", json("글", photo));
            UUID second = created("k2", json("글", photo));

            List<HttpResponse<String>> responses = concurrently(List.of(() -> delete(first), () -> delete(second), () -> delete(first)));

            assertThat(responses.stream().map(HttpResponse::statusCode)).filteredOn(s -> s == 204).hasSize(2);
            assertThat(p.mediaRow(photo).get("status")).isEqualTo("DELETING");
            assertThat(p.deletionJobs()).hasSize(1);
        }

        /** 가설: 계정 행을 먼저 잠그지 않거나 잠근 뒤 다시 확인하지 않으면, 기다리는 사이 탈퇴 처리가 시작된 계정으로 쓴다. */
        @Test
        @DisplayName("작성, 수정, 삭제가 계정 잠금을 기다리는 사이 계정이 파기 중이 되면 401 SESSION_UNAVAILABLE이고 아무것도 쓰지 않는다")
        void accountLeftWhileWaiting() throws Exception {
            UUID post = created("key", json("글"));
            List<String> before = snapshot();
            String leave = "UPDATE accounts SET status = 'PURGING', withdrawal_requested_at = now(), purge_after = now() "
                    + "WHERE id = (SELECT account_id FROM profiles WHERE id = ?)";
            String back = "UPDATE accounts SET status = 'ACTIVE', withdrawal_requested_at = NULL, purge_after = NULL "
                    + "WHERE id = (SELECT account_id FROM profiles WHERE id = ?)";

            for (Callable<HttpResponse<String>> call : List.<Callable<HttpResponse<String>>>of(() -> create("new", json("쓰면 안 됨")),
                    () -> patch(post, "{\"text\":\"쓰면 안 됨\"}"), () -> delete(post))) {
                unchanged(whileHolding(ACCOUNT_LOCK, List.of(me), call, leave), 401, "SESSION_UNAVAILABLE", before);
                jdbc.update(back, me);
            }
        }

        /** 가설: 프로필 행을 잡지 않으면 작성 키를 넣을 때 FK 위반(500)이 난다(PR #66 2차 리뷰와 같은 경우). */
        @Test
        @DisplayName("작성 중 프로필 행이 사라지면 FK 오류가 아니라 401 AUTHENTICATION_REQUIRED이고 아무것도 만들지 않는다")
        void profileRowGone() throws Exception {
            HttpResponse<String> res = whileHolding("DELETE FROM profiles WHERE id = ?", List.of(me), () -> create("key", json("글")), null);

            f.assertError(res, 401, "AUTHENTICATION_REQUIRED");
            assertThat(count("post_creation_keys")).isZero();
        }

        @Test
        @DisplayName("잠금을 기다린 수정의 수정 시각은 잠금을 얻은 뒤의 시각이다")
        void changeTimeReadAfterLock() throws Exception {
            UUID post = created("key", json("글"));

            HttpResponse<String> res = whileHolding("SELECT id FROM posts WHERE id = ? FOR UPDATE", List.of(post), () -> patch(post, "{\"text\":\"나중\"}"), null,
                    () -> clock.set(NOW.plusSeconds(10)));

            assertThat(expect(res, 200).get("updatedAt").asString()).isEqualTo(NOW.plusSeconds(10).toString());
        }

        /**
         * 가설: 만료 시각을 이미지 잠금을 기다리기 전에 정하면 기다린 만큼 보관이 짧아져, 작성 완료 후 24시간 안의 재시도가 새 글을 만든다
         * (PR #72 리뷰). 만료된 키를 다시 쓰는 경우도 같은 길을 지나는지 함께 본다.
         */
        @Test
        @DisplayName("이미지 잠금을 기다린 작성의 키는 기다리기 전이 아니라 작성을 마친 시각부터 24시간 보관한다")
        void keyExpiryCountsFromCompletion() throws Exception {
            UUID photo = p.media(me);
            jdbc.update("INSERT INTO post_creation_keys (profile_id, key, request_digest, post_id, expires_at) VALUES (?, 'expired', ?, uuidv7(), ?)",
                    me, new byte[] {1}, NOW.atOffset(ZoneOffset.UTC));

            for (String key : List.of("new", "expired")) {
                clock.reset();
                HttpResponse<String> res = whileHolding("SELECT id FROM media WHERE id = ? FOR UPDATE", List.of(photo),
                        () -> create(key, json("글", photo)), null, () -> clock.set(NOW.plusSeconds(10)));

                expect(res, 201);
                assertThat(at(jdbc.queryForMap("SELECT expires_at FROM post_creation_keys WHERE profile_id = ? AND key = ?", me, key).get("expires_at")))
                        .as(key).isEqualTo(NOW.plusSeconds(10).plus(Duration.ofHours(24)));
            }
        }

        private HttpResponse<String> whileHolding(String sql, List<Object> args, Callable<HttpResponse<String>> call, String change) throws Exception {
            return whileHolding(sql, args, call, change, () -> { });
        }

        /**
         * 다른 트랜잭션에서 sql을 실행한 채 요청을 보내 기다리게 하고, 같은 트랜잭션에서 change(인자는 현재 프로필, 없으면 null)를 실행해 커밋한
         * 뒤 응답을 돌려준다.
         */
        private HttpResponse<String> whileHolding(String sql, List<Object> args, Callable<HttpResponse<String>> call, String change, Runnable meanwhile)
                throws Exception {
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try (HeldLock held = HeldLock.on(sql, args.toArray())) {
                Future<HttpResponse<String>> waiting = pool.submit(call);
                held.awaitWaiters(1);
                meanwhile.run();
                if (change != null) {
                    assertThat(held.update(change, me)).isEqualTo(1);
                }
                held.commit();
                return waiting.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }

        private List<HttpResponse<String>> concurrently(List<Callable<HttpResponse<String>>> calls) throws Exception {
            ExecutorService pool = Executors.newFixedThreadPool(calls.size());
            try {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<HttpResponse<String>>> futures = new ArrayList<>();
                for (Callable<HttpResponse<String>> call : calls) {
                    futures.add(pool.submit(() -> {
                        start.await(5, TimeUnit.SECONDS);
                        return call.call();
                    }));
                }
                start.countDown();
                List<HttpResponse<String>> responses = new ArrayList<>();
                for (Future<HttpResponse<String>> future : futures) {
                    responses.add(future.get(60, TimeUnit.SECONDS));
                }
                return responses;
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
