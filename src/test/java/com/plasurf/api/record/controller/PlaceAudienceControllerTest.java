package com.plasurf.api.record.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
 * 장소를 저장한 프로필, 장소의 대표 리뷰 목록, 리뷰 ID 조회를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/places-and-records.md "장소를 저장한 프로필 조회", "장소의 대표 리뷰 목록 조회", "리뷰 ID로 대표 리뷰 조회",
 *       openapi member/places.yaml listPlaceSavers, member/records.yaml listPlaceRepresentativeReviews, getRepresentativeReview,
 *       policies/product-policy.md "콘텐츠와 프로필의 공개 범위"
 * 세 API는 읽기만 해서 실패한 요청 뒤 DB 확인은 따로 두지 않는다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("장소를 저장한 프로필과 대표 리뷰 조회 API")
class PlaceAudienceControllerTest {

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

    private HttpResponse<String> get(String path) throws Exception {
        return f.send("GET", path, f.bearer(me), null);
    }

    private JsonNode ok(String path) throws Exception {
        HttpResponse<String> res = get(path);
        assertThat(res.statusCode()).as(path).isEqualTo(200);
        f.assertNoStore(res);
        return f.body(res);
    }

    private static List<String> ids(JsonNode page) {
        List<String> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(item.get("id").asString()));
        return ids;
    }

    /** 저장 시각을 정해 저장한 기록 */
    private void saved(UUID profile, Instant at, String visibility) {
        p.record(profile, place).saved(at, null).visibility(visibility).insert();
    }

    /** 리뷰가 있는 기록. 마지막 내용 변경 시각을 정한다. */
    private UUID reviewed(UUID profile, Instant updatedAt, String visibility) {
        UUID review = UUID.randomUUID();
        p.record(profile, place).visibility(visibility).review(review, 2, new BigDecimal("4.5"), "본문", List.of()).insert();
        jdbc.update("UPDATE profile_places SET review_updated_at = ? WHERE review_id = ?", SocialFixture.ts(updatedAt), review);
        return review;
    }

    /** 내가 팔로우하는 공개 프로필 */
    private UUID followed() {
        UUID other = f.member();
        f.follow(me, other, false);
        return other;
    }

    /** 커서를 따라 끝까지 읽은 항목 ID */
    private List<String> all(String path, int limit) throws Exception {
        List<String> seen = new ArrayList<>();
        String cursor = null;
        do {
            JsonNode page = ok(path + (path.contains("?") ? "&" : "?") + "limit=" + limit + (cursor == null ? "" : "&cursor=" + cursor));
            seen.addAll(ids(page));
            cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asString();
        } while (cursor != null);
        return seen;
    }

    /** 같은 시각의 항목이 ID 내림차순으로 놓이도록 정렬한 ID 목록 */
    private static List<String> descending(List<UUID> ids) {
        return ids.stream().map(UUID::toString).sorted(java.util.Comparator.reverseOrder()).toList();
    }

    private static UUID max(UUID a, UUID b) {
        return a.toString().compareTo(b.toString()) > 0 ? a : b;
    }

    private static UUID min(UUID a, UUID b) {
        return a.toString().compareTo(b.toString()) > 0 ? b : a;
    }

    @Test
    @DisplayName("같은 공개 범위 픽스처에서 세 목록의 전체 항목 수는 장소 상세의 savedProfileCount, followingSavedProfileCount, followingReviewCount와 같다")
    void countsMatchDetail() throws Exception {
        Instant t = NOW.minus(Duration.ofHours(1));
        p.record(me, place).saved(t, null).visibility("PRIVATE").review(UUID.randomUUID(), 1, new BigDecimal("3.0"), "내 리뷰", List.of()).insert();
        UUID designatedMe = followed();
        f.follow(designatedMe, me, true);
        List<UUID> authors = new ArrayList<>(List.of(followed(), followed(), designatedMe, followed(), followed(), f.member(), f.member(),
                f.privateMember(), followed(), followed()));
        String[] visibility = {"PUBLIC", "PRIVATE", "CLOSE_FRIENDS", "CLOSE_FRIENDS", "PUBLIC", "PUBLIC", "CLOSE_FRIENDS", "PUBLIC", "PUBLIC",
                "PUBLIC"};
        List<UUID> reviews = new ArrayList<>();
        for (int i = 0; i < authors.size(); i++) {
            UUID review = UUID.randomUUID();
            p.record(authors.get(i), place).saved(t.minusSeconds(i), null).visibility(visibility[i])
                    .review(review, 1, new BigDecimal("4.0"), "리뷰", List.of()).insert();
            reviews.add(review);
        }
        p.restrictReview(reviews.get(4), authors.get(4));
        f.block(authors.get(8), me);
        f.restrict(authors.get(9), null);
        UUID followedNotSaved = followed();
        p.record(followedNotSaved, place).memo("저장하지 않은 기록").insert();

        JsonNode viewer = ok("/places/" + place).get("viewer");
        int visible = all("/places/" + place + "/savers", 3).size();
        int followingSaved = all("/places/" + place + "/savers?scope=following", 3).size();
        int followingReviews = all("/places/" + place + "/representative-reviews?scope=following", 3).size();

        assertThat(List.of(visible, followingSaved, followingReviews)).as("목록 수가 0이나 전체로 뭉개지지 않았는지").containsExactly(5, 3, 2);
        assertThat(visible).isEqualTo(viewer.get("savedProfileCount").asInt());
        assertThat(followingSaved).isEqualTo(viewer.get("followingSavedProfileCount").asInt());
        assertThat(followingReviews).isEqualTo(viewer.get("followingReviewCount").asInt());
    }

    @Nested
    @DisplayName("GET /places/{placeId}/savers")
    class Savers {

        private static final Instant T = NOW.minus(Duration.ofHours(1));

        @Test
        @DisplayName("visible은 내 저장(나만 보기 포함)과 지금 기록을 볼 수 있는 저장만, 저장 시각과 프로필 ID 내림차순으로 준다")
        void visible() throws Exception {
            saved(me, T, "PRIVATE");
            UUID sameTime = f.member();
            saved(sameTime, T, "PUBLIC");
            UUID older = f.member();
            saved(older, T.minusSeconds(60), "PUBLIC");
            UUID closeFriendOnly = f.member();
            saved(closeFriendOnly, T, "CLOSE_FRIENDS");
            UUID blocked = f.member();
            saved(blocked, T, "PUBLIC");
            f.block(blocked, me);
            UUID privateProfile = f.privateMember();
            saved(privateProfile, T, "PUBLIC");
            UUID restricted = f.member();
            saved(restricted, T, "PUBLIC");
            f.restrict(restricted, null);
            UUID notSaved = f.member();
            p.record(notSaved, place).memo("저장 안 함").insert();

            JsonNode page = ok("/places/" + place + "/savers");

            assertThat(ids(page)).containsExactly(max(me, sameTime).toString(), min(me, sameTime).toString(), older.toString());
            assertThat(page.get("items").get(0).propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo");
            assertThat(page.get("nextCursor").isNull()).isTrue();
            assertThat(ids(ok("/places/" + place + "/savers?scope=visible"))).isEqualTo(ids(page));
        }

        @Test
        @DisplayName("following은 내가 팔로우하고 기록을 볼 수 있는 저장만 준다(내 저장 제외, 친한 친구 공개는 상대가 나를 지정했을 때만)")
        void following() throws Exception {
            saved(me, T, "PUBLIC");
            UUID friend = followed();
            saved(friend, T, "PUBLIC");
            UUID designatedMe = f.member();
            f.follow(me, designatedMe, false);
            f.follow(designatedMe, me, true);
            saved(designatedMe, T.minusSeconds(1), "CLOSE_FRIENDS");
            UUID notDesignated = followed();
            saved(notDesignated, T, "CLOSE_FRIENDS");
            UUID stranger = f.member();
            saved(stranger, T, "PUBLIC");

            assertThat(ids(ok("/places/" + place + "/savers?scope=following"))).containsExactly(friend.toString(), designatedMe.toString());
        }

        @Test
        @DisplayName("다음 페이지는 커서로 이어 받고(같은 저장 시각이 페이지 경계에 걸쳐도 빠지거나 겹치지 않음), 다른 scope나 다른 장소의 커서는 400 INVALID_CURSOR다")
        void pages() throws Exception {
            List<UUID> sameTime = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                UUID saver = f.member();
                saved(saver, T, "PUBLIC");
                sameTime.add(saver);
            }
            UUID older = f.member();
            saved(older, T.minusSeconds(1), "PUBLIC");
            List<String> expected = new ArrayList<>(descending(sameTime));
            expected.add(older.toString());

            assertThat(all("/places/" + place + "/savers", 2)).containsExactlyElementsOf(expected);

            String next = ok("/places/" + place + "/savers?limit=1").get("nextCursor").asString();
            f.assertError(get("/places/" + place + "/savers?scope=following&cursor=" + next), 400, "INVALID_CURSOR");
            f.assertError(get("/places/" + p.place("다른 곳") + "/savers?cursor=" + next), 400, "INVALID_CURSOR");
        }

        @Test
        @DisplayName("오류와 검사 순서: 401 → limit → scope → cursor → 장소 404")
        void errors() throws Exception {
            UUID unknown = UUID.randomUUID();
            f.assertError(f.send("GET", "/places/" + unknown + "/savers?limit=0", null, null), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(get("/places/" + unknown + "/savers?limit=0&scope=x&cursor=bad"), 400, "VALIDATION_FAILED");
            for (String query : List.of("scope=", "scope=x", "scope=VISIBLE", "scope=visible&scope=visible", "limit=1&limit=1")) {
                f.assertError(get("/places/" + place + "/savers?" + query), 400, "VALIDATION_FAILED");
            }
            f.assertError(get("/places/" + unknown + "/savers?scope=x&cursor=bad"), 400, "VALIDATION_FAILED");
            f.assertError(get("/places/" + unknown + "/savers?cursor=bad"), 400, "INVALID_CURSOR");
            f.assertError(get("/places/" + unknown + "/savers"), 404, "NOT_FOUND");
            f.assertError(get("/places/xyz/savers"), 400, "VALIDATION_FAILED");
        }
    }

    @Nested
    @DisplayName("GET /places/{placeId}/representative-reviews")
    class Reviews {

        private static final Instant T = NOW.minus(Duration.ofHours(1));

        @Test
        @DisplayName("scope=following은 팔로우하고 읽을 수 있는 리뷰만, 마지막 내용 변경 시각과 리뷰 ID 내림차순으로 준다")
        void following() throws Exception {
            reviewed(me, T, "PUBLIC");
            UUID first = reviewed(followed(), T, "PUBLIC");
            UUID second = reviewed(followed(), T, "PUBLIC");
            UUID older = reviewed(followed(), T.minusSeconds(60), "PUBLIC");
            p.restrictReview(reviewed(followed(), T, "PUBLIC"), me);
            reviewed(followed(), T, "PRIVATE");
            reviewed(followed(), T, "CLOSE_FRIENDS");
            reviewed(f.member(), T, "PUBLIC");

            JsonNode page = ok("/places/" + place + "/representative-reviews?scope=following");

            assertThat(ids(page)).containsExactly(max(first, second).toString(), min(first, second).toString(), older.toString());
            JsonNode review = page.get("items").get(0);
            assertThat(review.propertyNames()).containsExactlyInAnyOrder("id", "rating", "text", "photos", "createdAt", "updatedAt", "version",
                    "author", "placeId");
            assertThat(review.get("placeId").asString()).isEqualTo(place.toString());
            assertThat(review.get("version").asString()).isEqualTo("2");
            assertThat(review.get("updatedAt").asString()).isEqualTo(T.toString());
        }

        @Test
        @DisplayName("지인 리뷰는 커서로 이어 받고(같은 변경 시각이 페이지 경계에 걸쳐도 빠지거나 겹치지 않음), 다른 장소의 커서는 400 INVALID_CURSOR다")
        void pages() throws Exception {
            List<UUID> sameTime = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                sameTime.add(reviewed(followed(), T, "PUBLIC"));
            }
            UUID older = reviewed(followed(), T.minusSeconds(1), "PUBLIC");
            List<String> expected = new ArrayList<>(descending(sameTime));
            expected.add(older.toString());

            assertThat(all("/places/" + place + "/representative-reviews?scope=following", 2)).containsExactlyElementsOf(expected);
            String cursor = ok("/places/" + place + "/representative-reviews?scope=following&limit=2").get("nextCursor").asString();
            f.assertError(get("/places/" + p.place("다른 곳") + "/representative-reviews?scope=following&cursor=" + cursor), 400, "INVALID_CURSOR");
        }

        @Test
        @DisplayName("profileId는 그 작성자의 읽을 수 있는 리뷰를 최대 1건과 nextCursor: null로 준다. 팔로우하지 않아도 되고 없으면 빈 목록이다")
        void byAuthor() throws Exception {
            UUID stranger = f.member();
            UUID review = reviewed(stranger, T, "PUBLIC");
            UUID hidden = f.member();
            reviewed(hidden, T, "PRIVATE");
            UUID mine = reviewed(me, T, "PRIVATE");
            p.restrictReview(mine, me);

            JsonNode page = ok("/places/" + place + "/representative-reviews?profileId=" + stranger);

            assertThat(ids(page)).containsExactly(review.toString());
            assertThat(page.get("nextCursor").isNull()).isTrue();
            assertThat(page.get("items").get(0).get("author").get("id").asString()).isEqualTo(stranger.toString());
            for (UUID author : List.of(hidden, f.member(), UUID.randomUUID())) {
                assertThat(ids(ok("/places/" + place + "/representative-reviews?profileId=" + author))).as(author.toString()).isEmpty();
            }
            assertThat(ids(ok("/places/" + place + "/representative-reviews?profileId=" + me))).as("작성자 자신은 제한된 자기 리뷰를 읽는다")
                    .containsExactly(mine.toString());
            assertThat(ids(ok("/places/" + p.place("다른 곳") + "/representative-reviews?profileId=" + stranger))).isEmpty();
        }

        @Test
        @DisplayName("오류와 검사 순서: 401 → limit → 조회 조건 → cursor → 장소 404")
        void errors() throws Exception {
            String base = "/places/" + place + "/representative-reviews?";
            UUID author = f.member();
            f.assertError(f.send("GET", base + "scope=following", null, null), 401, "AUTHENTICATION_REQUIRED");
            for (String query : List.of("", "scope=following&profileId=" + author, "scope=visible", "scope=", "profileId=", "profileId=xyz",
                    "profileId=1-1-1-1-1", "profileId=" + author + "&limit=1", "profileId=" + author + "&cursor=x",
                    "profileId=" + author + "&limit=", "scope=following&scope=following", "profileId=" + author + "&profileId=" + author,
                    "scope=following&limit=0", "limit=0", "cursor=bad")) {
                f.assertError(get(base + query), 400, "VALIDATION_FAILED");
            }
            UUID unknown = UUID.randomUUID();
            f.assertError(get("/places/" + unknown + "/representative-reviews?scope=following&cursor=bad"), 400, "INVALID_CURSOR");
            f.assertError(get("/places/" + unknown + "/representative-reviews?scope=following"), 404, "NOT_FOUND");
            f.assertError(get("/places/" + unknown + "/representative-reviews?profileId=" + author), 404, "NOT_FOUND");
        }
    }

    @Nested
    @DisplayName("GET /representative-reviews/{reviewId}")
    class ById {

        @Test
        @DisplayName("읽을 수 있는 리뷰는 작성자, 장소, 사진 열람 경로를 담아 주고 메모, 방문 상태, 제한 정보는 주지 않는다")
        void readable() throws Exception {
            UUID author = f.member();
            UUID photo = p.media(author, "READY", null);
            UUID review = UUID.randomUUID();
            p.record(author, place).memo("메모").status("VISITED").review(review, 3, new BigDecimal("4.0"), "좋다", List.of(photo)).insert();

            JsonNode body = ok("/representative-reviews/" + review);

            assertThat(body.propertyNames()).containsExactlyInAnyOrder("id", "rating", "text", "photos", "createdAt", "updatedAt", "version",
                    "author", "placeId");
            assertThat(body.get("author").get("id").asString()).isEqualTo(author.toString());
            assertThat(body.get("version").asString()).isEqualTo("3");
            assertThat(body.get("photos").get(0).get("accessPath").asString())
                    .isEqualTo("/representative-reviews/" + review + "/photos/" + photo);
        }

        @Test
        @DisplayName("없거나 삭제됐거나 공개 범위 밖, 노출 제한, 숨긴 작성자, 어느 방향이든 차단이면 404다")
        void unreadable() throws Exception {
            List<UUID> reviews = new ArrayList<>();
            reviews.add(UUID.randomUUID());
            reviews.add(reviewed(f.member(), NOW, "PRIVATE"));
            reviews.add(reviewed(f.member(), NOW, "CLOSE_FRIENDS"));
            reviews.add(reviewed(f.privateMember(), NOW, "PUBLIC"));
            UUID restrictedAuthor = f.member();
            UUID restrictedReview = reviewed(restrictedAuthor, NOW, "PUBLIC");
            p.restrictReview(restrictedReview, restrictedAuthor);
            reviews.add(restrictedReview);
            UUID hiddenAuthor = f.member();
            reviews.add(reviewed(hiddenAuthor, NOW, "PUBLIC"));
            f.restrict(hiddenAuthor, null);
            UUID deletedAuthor = f.member();
            reviews.add(reviewed(deletedAuthor, NOW, "PUBLIC"));
            f.deleteProfile(deletedAuthor);
            UUID blocker = f.member();
            reviews.add(reviewed(blocker, NOW, "PUBLIC"));
            f.block(blocker, me);
            UUID blockedByMe = f.member();
            reviews.add(reviewed(blockedByMe, NOW, "PUBLIC"));
            f.block(me, blockedByMe);

            for (UUID review : reviews) {
                f.assertError(get("/representative-reviews/" + review), 404, "NOT_FOUND");
            }
        }

        @Test
        @DisplayName("지운 리뷰는 같은 장소에 새 리뷰를 써도 404이고, 작성자 자신은 제한된 나만 보기 리뷰도 읽는다")
        void deletedAndOwn() throws Exception {
            UUID author = f.member();
            UUID old = reviewed(author, NOW, "PUBLIC");
            jdbc.update("UPDATE profile_places SET review_id = ? WHERE review_id = ?", UUID.randomUUID(), old);
            f.assertError(get("/representative-reviews/" + old), 404, "NOT_FOUND");

            UUID mine = reviewed(me, NOW, "PRIVATE");
            p.restrictReview(mine, me);
            assertThat(ok("/representative-reviews/" + mine).get("id").asString()).isEqualTo(mine.toString());
        }

        @Test
        @DisplayName("토큰이 없으면 401, ID 형식이 틀리면 400이다")
        void errors() throws Exception {
            f.assertError(f.send("GET", "/representative-reviews/" + UUID.randomUUID(), null, null), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(get("/representative-reviews/xyz"), 400, "VALIDATION_FAILED");
        }
    }
}
