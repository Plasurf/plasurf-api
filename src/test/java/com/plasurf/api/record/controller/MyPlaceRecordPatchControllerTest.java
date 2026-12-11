package com.plasurf.api.record.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.media.service.MediaAttachmentService;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
import org.springframework.transaction.IllegalTransactionStateException;
import tools.jackson.databind.JsonNode;

/**
 * 내 장소 기록 변경을 실제 DB와 HTTP로 확인한다. 실패한 요청은 응답과 함께 DB가 그대로인지 본다.
 * 기준: plasurf-docs design/api/places-and-records.md "내 장소 기록 변경", "변경 요청 필드", "리뷰 쓰기·수정·삭제"(PR 20 = 0b6874c),
 *       design/api/openapi/member/records.yaml patchMyPlaceRecord, RecordPatch, ReviewPatch, ExistingReviewVersion,
 *       design/data-model.md profile_places, profile_place_photos, media, policies/product-policy.md "공통 입력 기준"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("내 장소 기록 변경 API")
class MyPlaceRecordPatchControllerTest {

    private static final Instant EARLIER = NOW.minus(Duration.ofDays(5));

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    FixedTestClock.Adjustable clock;

    @Autowired
    MediaAttachmentService mediaAttachmentService;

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

    private HttpResponse<String> patch(String body) throws Exception {
        return patch(f.bearer(me), place.toString(), body);
    }

    private HttpResponse<String> patch(String authorization, String placeId, String body) throws Exception {
        return f.send("PATCH", "/me/place-records/" + placeId, authorization, body);
    }

    private JsonNode ok(String body) throws Exception {
        HttpResponse<String> res = patch(body);
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        f.assertNoStore(res);
        return f.body(res);
    }

    private Map<String, Object> row() {
        return p.recordRow(me, place);
    }

    private static Instant at(Object timestamp) {
        return timestamp == null ? null : ((Timestamp) timestamp).toInstant();
    }

    private static String review(String expected, String content) {
        return "{\"expectedReview\":" + expected + ",\"representativeReview\":" + content + "}";
    }

    private static String expected(UUID id, long version) {
        return "{\"id\":\"" + id + "\",\"version\":\"" + version + "\"}";
    }

    /** 리뷰가 있는 기록(별점 4, 본문 "원래", 사진 두 장, 버전 3)을 넣고 리뷰 ID를 돌려준다. */
    private UUID existingReview(List<UUID> photos) {
        UUID review = UUID.randomUUID();
        p.record(me, place).saved(EARLIER, "heart").memo("메모").status("VISITED").visibility("CLOSE_FRIENDS")
                .review(review, 3, new BigDecimal("4.0"), "원래", photos).insert();
        return review;
    }

    @Nested
    @DisplayName("저장, 아이콘, 메모, 방문 상태, 공개 범위")
    class Fields {

        @Test
        @DisplayName("기록이 없으면 만들고, 보낸 필드만 반영한 전체 기록을 돌려준다(문서의 예시 응답 모양)")
        void createsRecord() throws Exception {
            JsonNode body = ok("{\"saved\":true,\"memo\":\"다음에 테라스 자리 확인\",\"visibility\":\"private\"}");

            assertThat(body.propertyNames()).containsExactlyInAnyOrder("placeId", "saved", "savedPlaceIconCode", "memo", "visitStatus",
                    "visibility", "representativeReview");
            assertThat(body.get("placeId").asString()).isEqualTo(place.toString());
            assertThat(body.get("saved").asBoolean()).isTrue();
            assertThat(body.get("savedPlaceIconCode").isNull()).isTrue();
            assertThat(body.get("memo").asString()).isEqualTo("다음에 테라스 자리 확인");
            assertThat(body.get("visitStatus").isNull()).isTrue();
            assertThat(body.get("visibility").asString()).isEqualTo("private");
            assertThat(body.get("representativeReview").isNull()).isTrue();
            Map<String, Object> row = row();
            assertThat(at(row.get("saved_at"))).isEqualTo(NOW);
            assertThat(row.get("status")).isEqualTo("NONE");
            assertThat(at(row.get("created_at"))).isEqualTo(NOW);
            assertThat(at(row.get("updated_at"))).isEqualTo(NOW);
        }

        @Test
        @DisplayName("이미 저장했으면 true를 다시 보내도 최초 저장 시각과 아이콘을 유지하고, 바뀐 것이 없어 기록 수정 시각도 그대로다")
        void savedAgainKeepsTime() throws Exception {
            p.record(me, place).saved(EARLIER, "star").insert();

            JsonNode body = ok("{\"saved\":true}");

            assertThat(body.get("savedPlaceIconCode").asString()).isEqualTo("star");
            assertThat(at(row().get("saved_at"))).isEqualTo(EARLIER);
            assertThat(at(row().get("updated_at"))).isEqualTo(PlaceFixture.RECORD_CREATED);
        }

        @Test
        @DisplayName("저장을 해제하면 저장 시각과 아이콘만 지우고 메모, 방문 상태, 공개 범위, 리뷰는 남는다. 다시 저장하면 새 시각이다")
        void unsaveThenSave() throws Exception {
            UUID review = existingReview(List.of());

            JsonNode unsaved = ok("{\"saved\":false}");

            assertThat(unsaved.get("saved").asBoolean()).isFalse();
            assertThat(unsaved.get("savedPlaceIconCode").isNull()).isTrue();
            assertThat(unsaved.get("memo").asString()).isEqualTo("메모");
            assertThat(unsaved.get("visitStatus").asString()).isEqualTo("visited");
            assertThat(unsaved.get("visibility").asString()).isEqualTo("closeFriends");
            assertThat(unsaved.get("representativeReview").get("id").asString()).isEqualTo(review.toString());
            assertThat(unsaved.get("representativeReview").get("version").asString()).as("저장 변경은 리뷰 버전과 무관").isEqualTo("3");
            assertThat(row().get("saved_at")).isNull();
            assertThat(at(row().get("updated_at"))).isEqualTo(NOW);

            ok("{\"saved\":true}");

            assertThat(at(row().get("saved_at"))).isEqualTo(NOW);
            assertThat(row().get("saved_icon_code")).isNull();
        }

        @Test
        @DisplayName("저장과 아이콘을 함께 보내면 반영하고, null을 보내면 아이콘만 지운다")
        void icon() throws Exception {
            assertThat(ok("{\"saved\":true,\"savedPlaceIconCode\":\"coffee\"}").get("savedPlaceIconCode").asString()).isEqualTo("coffee");
            assertThat(ok("{\"savedPlaceIconCode\":\"flag\"}").get("savedPlaceIconCode").asString()).isEqualTo("flag");

            JsonNode cleared = ok("{\"savedPlaceIconCode\":null}");

            assertThat(cleared.get("savedPlaceIconCode").isNull()).isTrue();
            assertThat(cleared.get("saved").asBoolean()).isTrue();
        }

        @Test
        @DisplayName("변경 후 저장하지 않은 기록에 아이콘을 지정하면 400이고 아무것도 반영하지 않는다. 제공하지 않은 코드도 400이다")
        void iconRequiresSaved() throws Exception {
            f.assertError(patch("{\"savedPlaceIconCode\":\"coffee\",\"memo\":\"남기면 안 됨\"}"), 400, "VALIDATION_FAILED");
            assertThat(row()).as("처음 만든 행도 되돌린다").isNull();

            p.record(me, place).saved(EARLIER, "star").memo("원래").insert();
            f.assertError(patch("{\"saved\":false,\"savedPlaceIconCode\":\"coffee\"}"), 400, "VALIDATION_FAILED");
            f.assertError(patch("{\"savedPlaceIconCode\":\"Coffee\"}"), 400, "VALIDATION_FAILED");
            f.assertError(patch("{\"savedPlaceIconCode\":\"\"}"), 400, "VALIDATION_FAILED");
            assertThat(at(row().get("saved_at"))).isEqualTo(EARLIER);
            assertThat(row().get("saved_icon_code")).isEqualTo("star");
            assertThat(row().get("memo")).isEqualTo("원래");
        }

        @Test
        @DisplayName("메모는 앞뒤 공백(탭, 줄바꿈 포함) 제거 → NFC → 코드 포인트 500자 검사이고, 비면 null이다")
        void memo() throws Exception {
            assertThat(ok("{\"memo\":\" \\te\\u0301 메모\\n안 줄\\n \"}").get("memo").asString()).isEqualTo("\u00e9 메모\n안 줄");
            assertThat(row().get("memo")).isEqualTo("\u00e9 메모\n안 줄");
            assertThat(ok("{\"memo\":\"   \\n\"}").get("memo").isNull()).isTrue();
            assertThat(ok("{\"memo\":\"" + "😀".repeat(500) + "\"}").get("memo").asString()).hasSize(1000);

            f.assertError(patch("{\"memo\":\"" + "😀".repeat(501) + "\"}"), 400, "VALIDATION_FAILED");
            f.assertError(patch("{\"memo\":\"a\\u0000b\"}"), 400, "VALIDATION_FAILED");
            assertThat(row().get("memo")).isEqualTo("😀".repeat(500));
            assertThat(ok("{\"memo\":null}").get("memo").isNull()).isTrue();
        }

        /**
         * 가설: 정규화 전에 짝 없는 서로게이트를 거절하지 않으면 UTF-8로 저장할 수 없는 값이 DB까지 가서 바뀌어 저장되거나 500이 된다.
         * 근거: plasurf-docs policies/product-policy.md "공통 입력 기준"(docs PR 27): 바꾸거나 지우지 않고 입력 오류, 보충 평면 문자는 허용.
         */
        @Test
        @DisplayName("메모와 리뷰 본문의 짝 없는 서로게이트는 400이고 DB가 그대로다. 이모지(서로게이트 쌍)는 그대로 저장한다")
        void rejectsLoneSurrogates() throws Exception {
            p.record(me, place).memo("원래").insert();
            Map<String, Integer> statuses = new LinkedHashMap<>();
            for (String memo : List.of("\\ud800", "\\udc00", "a\\ud800b", "\\udc00\\ud800", "😀\\ud83d")) {
                statuses.put(memo, patch("{\"memo\":\"" + memo + "\"}").statusCode());
            }
            statuses.put("리뷰 본문", patch(review("null", "{\"text\":\"a\\udfffb\"}")).statusCode());

            assertThat(statuses).allSatisfy((input, status) -> assertThat(status).as(input).isEqualTo(400));
            assertThat(row().get("memo")).isEqualTo("원래");
            assertThat(row().get("review_id")).isNull();
            assertThat(at(row().get("updated_at"))).isEqualTo(PlaceFixture.RECORD_CREATED);

            assertThat(ok("{\"memo\":\"\\ud83d\\ude00 커피 😀\"}").get("memo").asString()).isEqualTo("😀 커피 😀");
            assertThat(row().get("memo")).isEqualTo("😀 커피 😀");
        }

        @Test
        @DisplayName("방문 상태는 wantToGo, visited, null이고 공개 범위는 public, closeFriends, private다")
        void statusAndVisibility() throws Exception {
            assertThat(ok("{\"visitStatus\":\"wantToGo\"}").get("visitStatus").asString()).isEqualTo("wantToGo");
            assertThat(row().get("status")).isEqualTo("WANT_TO_VISIT");
            assertThat(ok("{\"visitStatus\":\"visited\",\"visibility\":\"closeFriends\"}").get("visibility").asString()).isEqualTo("closeFriends");
            assertThat(row().get("visibility")).isEqualTo("CLOSE_FRIENDS");
            assertThat(ok("{\"visitStatus\":null}").get("visitStatus").isNull()).isTrue();
            assertThat(row().get("status")).isEqualTo("NONE");
        }

        @Test
        @DisplayName("폐업 장소도 바꿀 수 있다")
        void closedPlace() throws Exception {
            place = p.place("폐업", "CLOSED");

            assertThat(ok("{\"saved\":true}").get("saved").asBoolean()).isTrue();
        }
    }

    @Nested
    @DisplayName("본문 형식과 값 범위(400 VALIDATION_FAILED)")
    class Body {

        @Test
        @DisplayName("빈 본문, 객체가 아닌 본문, 정하지 않은 필드, 타입이 틀리거나 null을 받지 않는 필드는 400이고 기록을 만들지 않는다")
        void rejectsShape() throws Exception {
            for (String body : List.of("{}", "[]", "null", "\"x\"", "not json", "{\"note\":\"x\"}", "{\"saved\":true,\"extra\":1}",
                    "{\"saved\":\"true\"}", "{\"saved\":null}", "{\"visibility\":null}", "{\"visibility\":\"PUBLIC\"}",
                    "{\"visibility\":\"\"}", "{\"visitStatus\":\"unset\"}", "{\"visitStatus\":\"\"}", "{\"memo\":3}",
                    "{\"savedPlaceIconCode\":1}")) {
                f.assertError(patch(body), 400, "VALIDATION_FAILED");
            }
            f.assertError(patch(f.bearer(me), place.toString(), null), 400, "VALIDATION_FAILED");
            assertThat(row()).isNull();
        }

        @Test
        @DisplayName("리뷰 두 필드는 함께 보내야 하고, 삭제(null)에는 기존 리뷰의 expectedReview가 필요하다")
        void rejectsReviewPairing() throws Exception {
            UUID review = UUID.randomUUID();
            for (String body : List.of("{\"representativeReview\":{\"rating\":4}}", "{\"expectedReview\":null}",
                    "{\"expectedReview\":" + expected(review, 1) + "}", review("null", "null"),
                    review("{\"id\":\"" + review + "\"}", "null"), review("{\"version\":\"1\"}", "null"),
                    review("{\"id\":\"" + review + "\",\"version\":\"1\",\"x\":1}", "null"), review("[]", "null"),
                    review("null", "[]"), review("null", "{\"rating\":4,\"note\":\"x\"}"))) {
                f.assertError(patch(body), 400, "VALIDATION_FAILED");
            }
            assertThat(row()).isNull();
        }

        @Test
        @DisplayName("버전은 1 이상의 정수 문자열, ID는 표준 UUID 문자열만 받는다")
        void rejectsExpectedFormat() throws Exception {
            UUID review = UUID.randomUUID();
            for (String expected : List.of("{\"id\":\"" + review + "\",\"version\":\"0\"}", "{\"id\":\"" + review + "\",\"version\":\"01\"}",
                    "{\"id\":\"" + review + "\",\"version\":3}", "{\"id\":\"" + review + "\",\"version\":\"3a\"}",
                    "{\"id\":\"1-1-1-1-1\",\"version\":\"3\"}", "{\"id\":\"xyz\",\"version\":\"3\"}")) {
                f.assertError(patch(review(expected, "null")), 400, "VALIDATION_FAILED");
            }
        }

        @Test
        @DisplayName("별점은 1~5의 0.5 단위 숫자나 null, 본문은 2,000자, 사진은 서로 다른 UUID 10개까지다")
        void rejectsReviewValues() throws Exception {
            List<String> photos = new ArrayList<>();
            for (int i = 0; i < 11; i++) {
                photos.add("\"" + UUID.randomUUID() + "\"");
            }
            String dup = "\"" + UUID.randomUUID() + "\"";
            for (String content : List.of("{\"rating\":0.5}", "{\"rating\":5.5}", "{\"rating\":4.25}", "{\"rating\":1.1}", "{\"rating\":\"4\"}",
                    "{\"rating\":true}", "{\"text\":\"" + "가".repeat(2001) + "\"}", "{\"text\":\"a\\u0000\"}", "{\"text\":1}",
                    "{\"photoIds\":null}", "{\"photoIds\":\"x\"}", "{\"photoIds\":[\"xyz\"]}", "{\"photoIds\":[" + dup + "," + dup + "]}",
                    "{\"photoIds\":[" + String.join(",", photos) + "]}")) {
                f.assertError(patch(review("null", content)), 400, "VALIDATION_FAILED");
            }
            assertThat(row()).isNull();
        }

        /** 본문을 바이트로 받게 바꾼 뒤에도 JSON이 아닌 형식은 전처럼 415다(PR #66 2차 리뷰의 별점 수정). */
        @Test
        @DisplayName("JSON이 아닌 Content-Type의 본문은 415 UNSUPPORTED_MEDIA_TYPE이고, application/*+json은 받는다")
        void mediaType() throws Exception {
            Map<String, Integer> statuses = new LinkedHashMap<>();
            for (String type : List.of("text/plain", "application/x-www-form-urlencoded", "not a type")) {
                HttpResponse<String> res = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                                + "/api/v1/me/place-records/" + place))
                        .header("Authorization", f.bearer(me)).header("Content-Type", type)
                        .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"saved\":true}")).build(), HttpResponse.BodyHandlers.ofString());
                statuses.put(type, res.statusCode());
            }
            assertThat(statuses).containsExactly(Map.entry("text/plain", 415), Map.entry("application/x-www-form-urlencoded", 415),
                    Map.entry("not a type", 415));
            HttpResponse<String> emptyText = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                            + "/api/v1/me/place-records/" + place))
                    .header("Authorization", f.bearer(me)).header("Content-Type", "text/plain")
                    .method("PATCH", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            f.assertError(emptyText, 415, "UNSUPPORTED_MEDIA_TYPE");
            assertThat(row()).isNull();
            HttpResponse<String> json = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                            + "/api/v1/me/place-records/" + place))
                    .header("Authorization", f.bearer(me)).header("Content-Type", "application/merge-patch+json; charset=utf-8")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"memo\":\"한글 메모\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(json.statusCode()).isEqualTo(200);
            assertThat(row().get("memo")).isEqualTo("한글 메모");
        }

        /**
         * 가설: isCompatibleWith(application/json)은 와일드카드(*\/*, application/*)도 맞다고 보고, 접미사만 보면 text/example+json도 통과한다.
         * 최상위 타입이 정확히 application이고 서브타입이 json이거나 와일드카드가 아닌 +json일 때만 받아야 한다(PR #66 3차 리뷰).
         */
        @Test
        @DisplayName("와일드카드 형식(*/*, application/*, application/*+json)과 application이 아닌 +json 형식은 415이고 기록을 바꾸지 않는다")
        void rejectsLooseJsonTypes() throws Exception {
            p.record(me, place).memo("원래").insert();
            Map<String, Integer> statuses = new LinkedHashMap<>();
            for (String type : List.of("*/*", "application/*", "application/*+json", "text/example+json", "text/json")) {
                statuses.put(type, sendWithType(type, "{\"memo\":\"바꾸면 안 됨\"}").statusCode());
            }

            assertThat(statuses).containsExactly(Map.entry("*/*", 415), Map.entry("application/*", 415), Map.entry("application/*+json", 415),
                    Map.entry("text/example+json", 415), Map.entry("text/json", 415));
            assertThat(row().get("memo")).isEqualTo("원래");
            assertThat(at(row().get("updated_at"))).isEqualTo(PlaceFixture.RECORD_CREATED);
            assertThat(sendWithType("Application/JSON; charset=UTF-8", "{\"memo\":\"대소문자\"}").statusCode()).isEqualTo(200);
            assertThat(sendWithType("application/vnd.plasurf+json", "{\"memo\":\"접미사\"}").statusCode()).isEqualTo(200);
        }

        private HttpResponse<String> sendWithType(String type, String body) throws Exception {
            return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/me/place-records/" + place))
                    .header("Authorization", f.bearer(me)).header("Content-Type", type)
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }

        /** 가설: 숫자를 double로 읽으면 4.5000000000000001이 4.5로 바뀌어 0.5 단위 검사를 통과한다(PR #66 2차 리뷰). */
        @Test
        @DisplayName("0.5 단위에 아주 작은 값이 붙은 별점(4.5000000000000001)도 400이고, 4.50처럼 0만 붙은 값은 받는다")
        void ratingPrecision() throws Exception {
            f.assertError(patch(review("null", "{\"rating\":4.5000000000000001}")), 400, "VALIDATION_FAILED");
            f.assertError(patch(review("null", "{\"rating\":0.9999999999999999999}")), 400, "VALIDATION_FAILED");
            assertThat(row()).isNull();

            assertThat(ok(review("null", "{\"rating\":4.50}")).get("representativeReview").get("rating").decimalValue()).isEqualByComparingTo("4.5");
        }

        /**
         * 가설: 0.5 단위 연산(곱셈, stripTrailingZeros)을 범위 검사보다 먼저 하면 지수가 극단적인 값에서 스케일이 넘쳐 500이 된다.
         * 범위(1~5)를 먼저 보면 연산 전에 400으로 끝난다(PR #66 4차 리뷰).
         * 확인(2026-12-12, 고치기 전): 500은 두 곳에서 났다. 100e2147483647은 stripTrailingZeros의 스케일 넘침(ArithmeticException),
         * 1e-2147483648, 1e2147483648, 0.5e-2147483647은 본문을 읽을 때 Jackson의 NumberFormatException(값 한도 초과)이었다.
         */
        @Test
        @DisplayName("지수가 극단적인 별점(1e-2147483647, 1e2147483647 등)은 500이 아니라 400 VALIDATION_FAILED다")
        void ratingExtremeExponent() throws Exception {
            Map<String, Integer> statuses = new LinkedHashMap<>();
            for (String rating : List.of("1e-2147483647", "1e2147483647", "1e-2147483648", "1e2147483648", "5e-2147483647", "-1e2147483647",
                    "0.5e-2147483647", "100e2147483647", "4.5e-2147483647")) {
                statuses.put(rating, patch(review("null", "{\"rating\":" + rating + "}")).statusCode());
            }

            assertThat(statuses).allSatisfy((rating, status) -> assertThat(status).as(rating).isEqualTo(400));
            assertThat(row()).isNull();
        }

        @Test
        @DisplayName("본문 2,000자(공백 정리 뒤)와 별점 1, 5, 정수 표기는 받는다")
        void acceptsBoundaries() throws Exception {
            JsonNode body = ok(review("null", "{\"rating\":5,\"text\":\"  " + "가".repeat(2000) + "  \"}"));

            assertThat(body.get("representativeReview").get("rating").decimalValue()).isEqualByComparingTo("5");
            assertThat(body.get("representativeReview").get("text").asString()).hasSize(2000);
        }
    }

    @Nested
    @DisplayName("검사 순서: 401 → 본문 400 → 장소 404 → 리뷰 버전 409 → 변경 후 상태 400 → 이미지")
    class Order {

        @Test
        @DisplayName("토큰이 없으면 본문과 경로가 잘못돼도 401, 본문 오류는 없는 장소보다 먼저 400이다")
        void authAndBodyFirst() throws Exception {
            f.assertError(patch(null, "xyz", "{}"), 401, "AUTHENTICATION_REQUIRED");
            f.assertError(patch(f.bearer(me), UUID.randomUUID().toString(), "{}"), 400, "VALIDATION_FAILED");
            f.assertError(patch(f.bearer(me), "xyz", "{\"saved\":true}"), 400, "VALIDATION_FAILED");
        }

        @Test
        @DisplayName("없는 장소는 리뷰 버전보다 먼저 404이고, 삭제된 프로필의 토큰은 409 PROFILE_UNAVAILABLE이다")
        void placeBeforeVersion() throws Exception {
            f.assertError(patch(f.bearer(me), UUID.randomUUID().toString(), review(expected(UUID.randomUUID(), 1), "null")), 404, "NOT_FOUND");
            String token = f.bearer(me);
            f.deleteProfile(me);
            f.assertError(patch(token, place.toString(), "{\"saved\":true}"), 409, "PROFILE_UNAVAILABLE");
        }

        @Test
        @DisplayName("리뷰 버전 409는 변경 후 상태(아이콘 조건, REVIEW_EMPTY)보다 먼저다")
        void versionBeforeState() throws Exception {
            UUID review = existingReview(List.of());
            jdbc.update("UPDATE profile_places SET saved_at = NULL, saved_icon_code = NULL WHERE profile_id = ?", me);

            f.assertError(patch("{\"savedPlaceIconCode\":\"coffee\"," + review(expected(review, 2), "{}").substring(1)), 409, "REVIEW_CHANGED");
            f.assertError(patch(review("null", "{\"text\":\" \"}")), 409, "REVIEW_CHANGED");
        }

        @Test
        @DisplayName("변경 후 상태 400은 이미지 409보다 먼저이고, 이미지 단계에서는 400 사유가 409 사유보다 먼저다")
        void stateBeforeImages() throws Exception {
            UUID pending = p.media(me, "PENDING", NOW.plus(Duration.ofDays(1)));
            UUID others = p.media(f.member());

            f.assertError(patch("{\"savedPlaceIconCode\":\"coffee\"," + review("null", "{\"photoIds\":[\"" + pending + "\"]}").substring(1)),
                    400, "VALIDATION_FAILED");
            f.assertError(patch(review("null", "{\"photoIds\":[\"" + pending + "\",\"" + others + "\"]}")), 400, "VALIDATION_FAILED");
            f.assertError(patch(review("null", "{\"photoIds\":[\"" + pending + "\"]}")), 409, "MEDIA_NOT_READY");
            assertThat(row()).isNull();
        }
    }

    @Nested
    @DisplayName("리뷰 쓰기, 수정, 삭제")
    class Reviews {

        @Test
        @DisplayName("새 리뷰는 새 ID, 버전 1, 작성과 수정 시각 지금이고 사진 순서를 지키며 첫 연결한 이미지의 미첨부 표시를 지운다")
        void creates() throws Exception {
            UUID first = p.media(me);
            UUID second = p.media(me, "READY", null);

            JsonNode body = ok(review("null", "{\"rating\":4.5,\"text\":\"창가 자리가 조용했다.\",\"photoIds\":[\"" + second + "\",\"" + first + "\"]}"));

            JsonNode rev = body.get("representativeReview");
            UUID id = UUID.fromString(rev.get("id").asString());
            assertThat(rev.get("version").asString()).isEqualTo("1");
            assertThat(rev.get("rating").decimalValue()).isEqualByComparingTo("4.5");
            assertThat(rev.get("text").asString()).isEqualTo("창가 자리가 조용했다.");
            assertThat(rev.get("createdAt").asString()).isEqualTo(NOW.toString());
            assertThat(rev.get("updatedAt").asString()).isEqualTo(NOW.toString());
            assertThat(rev.get("restricted").asBoolean()).isFalse();
            assertThat(rev.get("photos").get(0).get("id").asString()).isEqualTo(second.toString());
            assertThat(rev.get("photos").get(1).get("accessPath").asString()).isEqualTo("/representative-reviews/" + id + "/photos/" + first);
            assertThat(body.get("visibility").asString()).isEqualTo("public");
            assertThat(body.get("saved").asBoolean()).as("리뷰만 써도 저장하지 않는다").isFalse();
            assertThat(p.reviewPhotos(me, place)).containsExactly(second, first);
            assertThat(p.mediaRow(first).get("unattached_expires_at")).isNull();
            assertThat(row().get("review_id")).isEqualTo(id);
        }

        @Test
        @DisplayName("새 리뷰의 별점, 본문(공백 정리 뒤), 사진이 모두 비면 400 REVIEW_EMPTY이고 함께 보낸 저장도 반영하지 않는다")
        void emptyNewReview() throws Exception {
            for (String content : List.of("{}", "{\"rating\":null,\"text\":\"  \\n\",\"photoIds\":[]}")) {
                f.assertError(patch("{\"saved\":true," + review("null", content).substring(1)), 400, "REVIEW_EMPTY");
            }
            assertThat(row()).isNull();
        }

        @Test
        @DisplayName("보낸 구성 요소만 바꾸고 같은 ID, 최초 작성 시각을 유지하며 버전과 수정 시각을 올린다. 기록 수정 시각도 지금이다")
        void updatesPartially() throws Exception {
            UUID a = p.media(me, "READY", null);
            UUID b = p.media(me, "READY", null);
            UUID review = existingReview(List.of(a, b));

            JsonNode rev = ok(review(expected(review, 3), "{\"text\":\"바뀐 본문\"}")).get("representativeReview");

            assertThat(rev.get("id").asString()).isEqualTo(review.toString());
            assertThat(rev.get("version").asString()).isEqualTo("4");
            assertThat(rev.get("rating").decimalValue()).isEqualByComparingTo("4");
            assertThat(rev.get("text").asString()).isEqualTo("바뀐 본문");
            assertThat(rev.get("createdAt").asString()).isEqualTo(PlaceFixture.REVIEW_CREATED.toString());
            assertThat(rev.get("updatedAt").asString()).isEqualTo(NOW.toString());
            assertThat(p.reviewPhotos(me, place)).containsExactly(a, b);
            assertThat(at(row().get("updated_at"))).isEqualTo(NOW);
        }

        @Test
        @DisplayName("사진 순서만 바꿔도 버전을 올리고, 같은 내용을 다시 보내면 버전과 두 수정 시각을 그대로 둔다")
        void photoOrderAndNoop() throws Exception {
            UUID a = p.media(me, "READY", null);
            UUID b = p.media(me, "READY", null);
            UUID review = existingReview(List.of(a, b));

            JsonNode same = ok(review(expected(review, 3), "{\"rating\":4,\"text\":\"  원래 \",\"photoIds\":[\"" + a + "\",\"" + b + "\"]}"));

            assertThat(same.get("representativeReview").get("version").asString()).isEqualTo("3");
            assertThat(same.get("representativeReview").get("updatedAt").asString()).isEqualTo(PlaceFixture.REVIEW_UPDATED.toString());
            assertThat(at(row().get("updated_at"))).isEqualTo(PlaceFixture.RECORD_CREATED);

            JsonNode reordered = ok(review(expected(review, 3), "{\"photoIds\":[\"" + b + "\",\"" + a + "\"]}"));

            assertThat(reordered.get("representativeReview").get("version").asString()).isEqualTo("4");
            assertThat(p.reviewPhotos(me, place)).containsExactly(b, a);
        }

        @Test
        @DisplayName("적용한 결과가 모두 비거나 null을 보내면 리뷰를 지우고 사진 연결도 지운다. 저장, 메모, 방문 상태, 공개 범위는 남는다")
        void deletes() throws Exception {
            UUID a = p.media(me, "READY", null);
            UUID review = existingReview(List.of(a));

            JsonNode body = ok(review(expected(review, 3), "{\"rating\":null,\"text\":\"\",\"photoIds\":[]}"));

            assertThat(body.get("representativeReview").isNull()).isTrue();
            assertThat(body.get("saved").asBoolean()).isTrue();
            assertThat(body.get("memo").asString()).isEqualTo("메모");
            assertThat(body.get("visitStatus").asString()).isEqualTo("visited");
            assertThat(body.get("visibility").asString()).isEqualTo("closeFriends");
            Map<String, Object> row = row();
            for (String column : List.of("review_id", "review_version", "rating", "review", "review_created_at", "review_updated_at")) {
                assertThat(row.get(column)).as(column).isNull();
            }
            assertThat(p.reviewPhotos(me, place)).isEmpty();
        }

        @Test
        @DisplayName("representativeReview: null로 지운 뒤 다시 쓰면 새 ID와 버전 1이다")
        void deleteThenRewrite() throws Exception {
            UUID review = existingReview(List.of());

            assertThat(ok(review(expected(review, 3), "null")).get("representativeReview").isNull()).isTrue();
            JsonNode rewritten = ok(review("null", "{\"rating\":3}")).get("representativeReview");

            assertThat(rewritten.get("id").asString()).isNotEqualTo(review.toString());
            assertThat(rewritten.get("version").asString()).isEqualTo("1");
            assertThat(rewritten.get("createdAt").asString()).isEqualTo(NOW.toString());
        }

        @Test
        @DisplayName("ID나 버전이 다르거나, 새 리뷰인데 이미 리뷰가 있거나, 리뷰가 없는데 기존 리뷰로 보내면 409이고 함께 보낸 필드도 반영하지 않는다")
        void staleReview() throws Exception {
            UUID review = existingReview(List.of());
            for (String expected : List.of(expected(review, 2), expected(review, 4), expected(UUID.randomUUID(), 3), "null")) {
                f.assertError(patch("{\"memo\":\"바꾸면 안 됨\",\"saved\":false," + review(expected, "{\"text\":\"덮어쓰기\"}").substring(1)),
                        409, "REVIEW_CHANGED");
            }
            Map<String, Object> row = row();
            assertThat(row.get("memo")).isEqualTo("메모");
            assertThat(at(row.get("saved_at"))).isEqualTo(EARLIER);
            assertThat(row.get("review")).isEqualTo("원래");
            assertThat(row.get("review_version")).isEqualTo(3L);

            place = p.place("리뷰 없는 곳");
            f.assertError(patch(review(expected(review, 3), "null")), 409, "REVIEW_CHANGED");
            assertThat(row()).isNull();
        }

        @Test
        @DisplayName("노출 제한된 리뷰를 고쳐도 제한은 그대로다(같은 리뷰 ID)")
        void keepsRestriction() throws Exception {
            UUID review = existingReview(List.of());
            p.restrictReview(review, me);

            JsonNode rev = ok(review(expected(review, 3), "{\"text\":\"고친 본문\"}")).get("representativeReview");

            assertThat(rev.get("id").asString()).isEqualTo(review.toString());
            assertThat(rev.get("restricted").asBoolean()).isTrue();
        }
    }

    @Nested
    @DisplayName("이미지")
    class Images {

        @Test
        @DisplayName("없는 이미지, 다른 프로필의 이미지, 처리에 실패한 이미지는 400이고 아무것도 반영하지 않는다")
        void rejectsInvalid() throws Exception {
            p.record(me, place).memo("원래").insert();
            for (UUID media : List.of(UUID.randomUUID(), p.media(f.member()), p.media(me, "FAILED", null))) {
                f.assertError(patch("{\"memo\":\"바꾸면 안 됨\"," + review("null", "{\"photoIds\":[\"" + media + "\"]}").substring(1)),
                        400, "VALIDATION_FAILED");
            }
            assertThat(row().get("memo")).isEqualTo("원래");
            assertThat(at(row().get("updated_at"))).isEqualTo(PlaceFixture.RECORD_CREATED);
            assertThat(row().get("review_id")).isNull();
            assertThat(p.reviewPhotos(me, place)).isEmpty();
        }

        @Test
        @DisplayName("준비 중, 삭제 중, 미첨부 기한이 지난 이미지는 409 MEDIA_NOT_READY이고 아무것도 반영하지 않는다")
        void rejectsNotReady() throws Exception {
            for (UUID media : List.of(p.media(me, "PENDING", NOW.plus(Duration.ofDays(1))), p.media(me, "DELETING", null),
                    p.media(me, "READY", NOW), p.media(me, "READY", NOW.minusSeconds(1)))) {
                Object before = p.mediaRow(media).get("unattached_expires_at");
                f.assertError(patch("{\"saved\":true," + review("null", "{\"photoIds\":[\"" + media + "\"]}").substring(1)), 409, "MEDIA_NOT_READY");
                assertThat(p.mediaRow(media).get("unattached_expires_at")).as("미첨부 표시도 되돌린다").isEqualTo(before);
            }
            assertThat(row()).isNull();
        }

        @Test
        @DisplayName("쓸 수 있는 이미지와 삭제 중인 이미지를 함께 보내면 409이고, 쓸 수 있는 이미지의 미첨부 표시도 그대로다")
        void mixedKeepsUnattached() throws Exception {
            UUID usable = p.media(me);
            Object before = p.mediaRow(usable).get("unattached_expires_at");

            f.assertError(patch(review("null", "{\"photoIds\":[\"" + usable + "\",\"" + p.media(me, "DELETING", null) + "\"]}")),
                    409, "MEDIA_NOT_READY");

            assertThat(before).isNotNull();
            assertThat(p.mediaRow(usable).get("unattached_expires_at")).isEqualTo(before);
            assertThat(row()).isNull();
        }

        @Test
        @DisplayName("이미 다른 곳에 연결된 내 이미지(미첨부 기한 없음)는 다시 쓸 수 있다")
        void reusesAttached() throws Exception {
            UUID media = p.media(me, "READY", null);
            p.record(me, p.place("다른 곳")).review(UUID.randomUUID(), 1, null, "다른 리뷰", List.of(media)).insert();

            JsonNode body = ok(review("null", "{\"photoIds\":[\"" + media + "\"]}"));

            assertThat(body.get("representativeReview").get("photos").get(0).get("id").asString()).isEqualTo(media.toString());
        }
    }

    @Nested
    @DisplayName("마지막 연결이 사라진 이미지")
    class LastLink {

        @Test
        @DisplayName("사진을 바꿔 빠진 이미지가 어디에도 연결이 없으면 DELETING으로 바꾸고 표시용 파일 삭제 작업 1건을 함께 등록한다")
        void replacedPhoto() throws Exception {
            UUID kept = p.media(me, "READY", null);
            UUID dropped = p.media(me, "READY", null);
            UUID review = existingReview(List.of(kept, dropped));

            ok(review(expected(review, 3), "{\"photoIds\":[\"" + kept + "\"]}"));

            assertThat(p.mediaRow(dropped).get("status")).isEqualTo("DELETING");
            assertThat(at(p.mediaRow(dropped).get("updated_at"))).isEqualTo(NOW);
            assertThat(p.mediaRow(kept).get("status")).isEqualTo("READY");
            List<Map<String, Object>> jobs = p.deletionJobs();
            assertThat(jobs).hasSize(1);
            assertThat(jobs.getFirst().get("owner_profile_id")).isEqualTo(me);
            assertThat(jobs.getFirst().get("object_key")).isEqualTo("media/" + dropped);
            assertThat(jobs.getFirst().get("status")).isEqualTo("QUEUED");
            assertThat(jobs.getFirst().get("attempt_count")).isEqualTo(0);
            assertThat(jobs.getFirst().get("account_purge_job_id")).isNull();
            assertThat(at(jobs.getFirst().get("created_at"))).isEqualTo(NOW);
        }

        @Test
        @DisplayName("리뷰를 지우면 사진 전부가 대상이다")
        void deletedReview() throws Exception {
            UUID a = p.media(me, "READY", null);
            UUID b = p.media(me, "READY", null);
            UUID review = existingReview(List.of(a, b));

            ok(review(expected(review, 3), "null"));

            assertThat(p.mediaRow(a).get("status")).isEqualTo("DELETING");
            assertThat(p.mediaRow(b).get("status")).isEqualTo("DELETING");
            assertThat(p.deletionJobs()).extracting(job -> job.get("object_key")).containsExactlyInAnyOrder("media/" + a, "media/" + b);
        }

        /** 트랜잭션 밖에서 부르면 잠금이 문장마다 풀려 확인과 연결이 갈라진다. 부르는 쪽 트랜잭션이 없으면 예외여야 한다(PR #66 3차 리뷰). */
        @Test
        @DisplayName("이미지 연결 처리를 트랜잭션 밖에서 부르면 IllegalTransactionStateException이다")
        void mediaRelinkRequiresTransaction() {
            UUID media = p.media(me, "READY", null);

            assertThatThrownBy(() -> mediaAttachmentService.lockForRelink(me, List.of(media), List.of()))
                    .isInstanceOf(IllegalTransactionStateException.class);
            assertThatThrownBy(() -> mediaAttachmentService.releaseUnreferenced(List.of(media), NOW))
                    .isInstanceOf(IllegalTransactionStateException.class);
            assertThat(p.mediaRow(media).get("status")).isEqualTo("READY");
            assertThat(p.deletionJobs()).isEmpty();
        }

        @Test
        @DisplayName("다른 리뷰, 프로필 사진, 게시글 사진에 연결이 남아 있으면 상태를 그대로 두고 작업을 만들지 않는다")
        void stillLinkedElsewhere() throws Exception {
            UUID inReview = p.media(me, "READY", null);
            UUID asProfilePhoto = p.media(me, "READY", null);
            UUID inPost = p.media(me, "READY", null);
            p.record(me, p.place("다른 곳")).review(UUID.randomUUID(), 1, null, "다른 리뷰", List.of(inReview)).insert();
            p.profilePhoto(me, asProfilePhoto);
            p.postPhoto(me, place, inPost);
            UUID review = existingReview(List.of(inReview, asProfilePhoto, inPost));

            ok(review(expected(review, 3), "null"));

            for (UUID media : List.of(inReview, asProfilePhoto, inPost)) {
                assertThat(p.mediaRow(media).get("status")).as(media.toString()).isEqualTo("READY");
            }
            assertThat(p.deletionJobs()).isEmpty();
        }

        @Test
        @DisplayName("사진 순서만 바꾸거나 같은 사진으로 다시 보내면 빠진 이미지가 없어 아무것도 지우지 않는다")
        void reorderOnly() throws Exception {
            UUID a = p.media(me, "READY", null);
            UUID b = p.media(me, "READY", null);
            UUID review = existingReview(List.of(a, b));

            ok(review(expected(review, 3), "{\"photoIds\":[\"" + b + "\",\"" + a + "\"]}"));

            assertThat(p.mediaRow(a).get("status")).isEqualTo("READY");
            assertThat(p.mediaRow(b).get("status")).isEqualTo("READY");
            assertThat(p.deletionJobs()).isEmpty();
        }

        @Test
        @DisplayName("빠질 이미지가 있어도 새로 붙일 이미지가 쓸 수 없어 실패하면 연결, 상태, 작업이 모두 그대로다")
        void failedRequestKeepsLinks() throws Exception {
            UUID dropped = p.media(me, "READY", null);
            UUID review = existingReview(List.of(dropped));

            f.assertError(patch(review(expected(review, 3), "{\"photoIds\":[\"" + p.media(me, "PENDING", NOW.plus(Duration.ofDays(1))) + "\"]}")),
                    409, "MEDIA_NOT_READY");

            assertThat(p.mediaRow(dropped).get("status")).isEqualTo("READY");
            assertThat(p.reviewPhotos(me, place)).containsExactly(dropped);
            assertThat(p.deletionJobs()).isEmpty();
        }
    }

    @Nested
    @DisplayName("동시 처리")
    class Concurrency {

        /**
         * 가설: 기록을 잠그지 않고 버전을 확인하면 같은 버전을 본 수정이 여럿 성공해 버전이 한 번만 오르거나 서로 덮어쓴다.
         * 잠그면 먼저 커밋한 하나만 200이고 나머지는 바뀐 버전을 보고 409다.
         */
        @Test
        @DisplayName("같은 버전을 본 리뷰 수정 8건이 동시에 오면 하나만 200이고 나머지는 409 REVIEW_CHANGED다. 버전은 한 번만 오른다")
        void oneEditWins() throws Exception {
            UUID review = existingReview(List.of());
            String token = f.bearer(me);
            List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String body = review(expected(review, 3), "{\"text\":\"동시 수정 " + i + "\"}");
                calls.add(() -> patch(token, place.toString(), body));
            }

            List<Integer> statuses = concurrently(calls).stream().map(HttpResponse::statusCode).toList();

            assertThat(statuses).filteredOn(s -> s == 200).hasSize(1);
            assertThat(statuses).filteredOn(s -> s == 409).hasSize(7);
            assertThat(row().get("review_version")).isEqualTo(4L);
        }

        @Test
        @DisplayName("기록이 없는 장소에 첫 변경 8건이 동시에 와도 모두 200이고 기록은 하나다")
        void concurrentFirstWrites() throws Exception {
            String token = f.bearer(me);
            List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String body = "{\"memo\":\"메모 " + i + "\",\"saved\":true}";
                calls.add(() -> patch(token, place.toString(), body));
            }

            assertThat(concurrently(calls)).allSatisfy(res -> assertThat(res.statusCode()).isEqualTo(200));
            assertThat(p.recordCount()).isEqualTo(1);
            assertThat(at(row().get("saved_at"))).isEqualTo(NOW);
        }

        /**
         * 가설: 리뷰를 바꾸는 요청이 계정 행을 잠그지 않으면, 계정 파기가 계정 행을 쥐고 있어도 기다리지 않고 바로 끝난다.
         * 계정 행을 다른 트랜잭션이 잠근 동안 리뷰 변경은 기다리고, 리뷰를 건드리지 않는 변경은 바로 끝나는지 본다.
         */
        @Test
        @DisplayName("리뷰를 바꾸는 요청은 계정 행 잠금을 기다리고, 리뷰를 건드리지 않는 요청은 기다리지 않는다")
        void reviewWaitsForAccountLock() throws Exception {
            UUID review = existingReview(List.of());
            String token = f.bearer(me);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try (Connection purge = Objects.requireNonNull(PostgresTestDatabase.migrateJdbc().getDataSource()).getConnection()) {
                purge.setAutoCommit(false);
                try (PreparedStatement lock = purge.prepareStatement(
                        "SELECT a.id FROM accounts a JOIN profiles p ON p.account_id = a.id WHERE p.id = ? FOR UPDATE OF a")) {
                    lock.setObject(1, me);
                    lock.executeQuery().close();
                }

                assertThat(patch("{\"memo\":\"잠금과 무관\"}").statusCode()).isEqualTo(200);
                Future<HttpResponse<String>> waiting = pool.submit(() -> patch(token, place.toString(),
                        review(expected(review, 3), "{\"text\":\"잠금 뒤\"}")));
                assertThatThrownBy(() -> waiting.get(2, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);

                purge.rollback();
                assertThat(waiting.get(30, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            } finally {
                pool.shutdownNow();
            }
            assertThat(row().get("review")).isEqualTo("잠금 뒤");
        }

        /**
         * 가설: 인증을 통과한 뒤 잠금을 기다리는 사이에 계정이나 프로필을 쓸 수 없게 되어도, 잠근 뒤 다시 확인하지 않으면 그대로 쓴다.
         * 다른 트랜잭션이 계정 행(리뷰 변경)이나 기록 행(리뷰 외 변경)을 쥔 채 상태를 바꾸고 커밋하면, 기다리던 요청은 인증 계층과 같은
         * 오류로 끝나고 아무것도 쓰지 않아야 한다.
         */
        @Test
        @DisplayName("리뷰 변경이 계정 잠금을 기다리는 사이 계정이 탈퇴 처리 중이 되면 401 SESSION_UNAVAILABLE이고 아무것도 쓰지 않는다")
        void accountLeftWhileWaitingForReview() throws Exception {
            UUID review = existingReview(List.of());

            HttpResponse<String> res = whileHolding(ACCOUNT_LOCK, me, review(expected(review, 3), "{\"text\":\"쓰면 안 됨\"}"),
                    "UPDATE accounts SET status = 'PURGING', withdrawal_requested_at = now(), purge_after = now() "
                            + "WHERE id = (SELECT account_id FROM profiles WHERE id = ?)");

            f.assertError(res, 401, "SESSION_UNAVAILABLE");
            assertThat(row().get("review")).isEqualTo("원래");
            assertThat(row().get("review_version")).isEqualTo(3L);
        }

        @Test
        @DisplayName("리뷰 변경이 계정 잠금을 기다리는 사이 프로필이 삭제되면 409 PROFILE_UNAVAILABLE이고 아무것도 쓰지 않는다")
        void profileDeletedWhileWaitingForReview() throws Exception {
            UUID review = existingReview(List.of());

            HttpResponse<String> res = whileHolding(ACCOUNT_LOCK, me, review(expected(review, 3), "{\"text\":\"쓰면 안 됨\"}"),
                    "UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, nickname = NULL, visibility = NULL, "
                            + "deleted_at = now() WHERE id = ?");

            f.assertError(res, 409, "PROFILE_UNAVAILABLE");
            assertThat(row().get("review")).isEqualTo("원래");
        }

        @Test
        @DisplayName("리뷰 외 변경이 기록 잠금을 기다리는 사이 계정이 탈퇴 처리 중이 되면 401 SESSION_UNAVAILABLE이고 아무것도 쓰지 않는다")
        void accountLeftWhileWaitingForRecord() throws Exception {
            existingReview(List.of());

            HttpResponse<String> res = whileHolding(RECORD_LOCK, me, "{\"memo\":\"쓰면 안 됨\"}",
                    "UPDATE accounts SET status = 'PURGING', withdrawal_requested_at = now(), purge_after = now() "
                            + "WHERE id = (SELECT account_id FROM profiles WHERE id = ?)");

            f.assertError(res, 401, "SESSION_UNAVAILABLE");
            assertThat(row().get("memo")).isEqualTo("메모");
        }

        /**
         * 가설: 기록 행을 INSERT한 뒤에야 계정과 프로필을 다시 확인하면, 그 사이 프로필 행이 사라질 때 FK 위반(500)이 난다.
         * 다른 트랜잭션이 프로필 행을 지우고 커밋하기 전에 요청을 보내 기다리게 한다. 커밋 뒤 요청은 인증 계층이 프로필 행이 없을 때 주는
         * 401 AUTHENTICATION_REQUIRED로 끝나고 기록을 만들지 않아야 한다(PR #66 2차 리뷰).
         */
        @Test
        @DisplayName("리뷰 변경 중 프로필 행이 사라지면 FK 오류가 아니라 401 AUTHENTICATION_REQUIRED이고 기록을 만들지 않는다")
        void profileRowGoneBeforeInsertForReview() throws Exception {
            HttpResponse<String> res = afterUncommitted("DELETE FROM profiles WHERE id = ?", review("null", "{\"rating\":4}"));

            f.assertError(res, 401, "AUTHENTICATION_REQUIRED");
            assertThat(p.recordCount()).isZero();
        }

        @Test
        @DisplayName("리뷰 외 첫 변경 중 프로필 행이 사라지면 FK 오류가 아니라 401 AUTHENTICATION_REQUIRED이고 기록을 만들지 않는다")
        void profileRowGoneBeforeInsertForFields() throws Exception {
            HttpResponse<String> res = afterUncommitted("DELETE FROM profiles WHERE id = ?", "{\"memo\":\"쓰면 안 됨\"}");

            f.assertError(res, 401, "AUTHENTICATION_REQUIRED");
            assertThat(p.recordCount()).isZero();
        }

        /** 다른 트랜잭션에서 sql(첫 인자 = 현재 프로필)을 실행만 하고 커밋하지 않은 채 요청을 보내 기다리게 한 뒤, 커밋하고 응답을 돌려준다. */
        private HttpResponse<String> afterUncommitted(String sql, String body) throws Exception {
            String token = f.bearer(me);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try (Connection other = Objects.requireNonNull(PostgresTestDatabase.migrateJdbc().getDataSource()).getConnection()) {
                other.setAutoCommit(false);
                try (PreparedStatement change = other.prepareStatement(sql)) {
                    change.setObject(1, me);
                    assertThat(change.executeUpdate()).isEqualTo(1);
                }
                Future<HttpResponse<String>> waiting = pool.submit(() -> patch(token, place.toString(), body));
                assertThatThrownBy(() -> waiting.get(2, TimeUnit.SECONDS)).as("프로필 행을 기다려야 한다").isInstanceOf(TimeoutException.class);
                other.commit();
                return waiting.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }

        /**
         * 가설: 변경 시각을 잠금 전에 읽으면, 시각을 먼저 읽고 잠금을 나중에 얻은 요청이 더 최근의 수정 시각을 과거 값으로 덮어써
         * 목록 정렬(기록 수정 시각)이 거꾸로 간다. 기록 행을 쥔 다른 트랜잭션이 더 늦은 시각으로 고치고 커밋하는 동안 시계를 옮긴다.
         * 기다리던 요청이 쓰는 수정 시각과 저장 시각은 잠금을 얻은 뒤의 시각이어야 한다(PR #66 2차 리뷰).
         */
        @Test
        @DisplayName("기록 잠금을 기다린 요청의 수정 시각과 저장 시각은 잠금을 얻은 뒤의 시각이다")
        void changeTimeReadAfterLock() throws Exception {
            p.record(me, place).memo("원래").insert();
            String token = f.bearer(me);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            HttpResponse<String> res;
            try (Connection other = Objects.requireNonNull(PostgresTestDatabase.migrateJdbc().getDataSource()).getConnection()) {
                other.setAutoCommit(false);
                try (PreparedStatement lock = other.prepareStatement(RECORD_LOCK)) {
                    lock.setObject(1, me);
                    lock.executeQuery().close();
                }
                Future<HttpResponse<String>> waiting = pool.submit(() -> patch(token, place.toString(), "{\"saved\":true,\"memo\":\"나중\"}"));
                assertThatThrownBy(() -> waiting.get(2, TimeUnit.SECONDS)).as("기록 잠금을 기다려야 한다").isInstanceOf(TimeoutException.class);
                clock.set(NOW.plusSeconds(10));
                try (PreparedStatement first = other.prepareStatement("UPDATE profile_places SET memo = '먼저', updated_at = ? WHERE profile_id = ?")) {
                    first.setObject(1, NOW.plusSeconds(5).atOffset(java.time.ZoneOffset.UTC));
                    first.setObject(2, me);
                    assertThat(first.executeUpdate()).isEqualTo(1);
                }
                other.commit();
                res = waiting.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
                clock.reset();
            }

            assertThat(res.statusCode()).isEqualTo(200);
            assertThat(at(row().get("updated_at"))).as("먼저 커밋한 수정(NOW+5s)보다 뒤").isEqualTo(NOW.plusSeconds(10));
            assertThat(at(row().get("saved_at"))).isEqualTo(NOW.plusSeconds(10));
            assertThat(row().get("memo")).isEqualTo("나중");
        }

        private static final String ACCOUNT_LOCK = "SELECT a.id FROM accounts a JOIN profiles p ON p.account_id = a.id WHERE p.id = ? FOR UPDATE OF a";
        private static final String RECORD_LOCK = "SELECT id FROM profile_places WHERE profile_id = ? FOR UPDATE";

        /**
         * 다른 트랜잭션에서 lockSql로 행을 잠근 채 요청을 보내 기다리게 하고, 같은 트랜잭션에서 change를 실행해 커밋한 뒤 응답을 돌려준다.
         * 두 SQL 모두 첫 번째 인자로 profile을 받는다.
         */
        private HttpResponse<String> whileHolding(String lockSql, UUID profile, String body, String change) throws Exception {
            String token = f.bearer(me);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try (Connection other = Objects.requireNonNull(PostgresTestDatabase.migrateJdbc().getDataSource()).getConnection()) {
                other.setAutoCommit(false);
                try (PreparedStatement lock = other.prepareStatement(lockSql)) {
                    lock.setObject(1, profile);
                    lock.executeQuery().close();
                }
                Future<HttpResponse<String>> waiting = pool.submit(() -> patch(token, place.toString(), body));
                assertThatThrownBy(() -> waiting.get(2, TimeUnit.SECONDS)).as("잠금을 기다려야 한다").isInstanceOf(TimeoutException.class);
                try (PreparedStatement update = other.prepareStatement(change)) {
                    update.setObject(1, profile);
                    assertThat(update.executeUpdate()).isEqualTo(1);
                }
                other.commit();
                return waiting.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }

        /**
         * 가설: 미첨부 기한을 이미지 잠금 전에 읽은 시각으로 판정하면, 잠금을 기다리는 사이 기한이 지난 이미지를 연결할 수 있다.
         * 이미지 행을 다른 트랜잭션이 쥔 동안 시계를 기한 뒤로 옮기고 놓으면, 기다리던 요청은 409여야 한다.
         */
        @Test
        @DisplayName("이미지 잠금을 기다리는 사이 미첨부 기한이 지나면 409 MEDIA_NOT_READY이고 연결하지 않는다")
        void unattachedExpiresWhileWaiting() throws Exception {
            UUID media = p.media(me, "READY", NOW.plusSeconds(60));
            String token = f.bearer(me);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            HttpResponse<String> res;
            try (Connection other = Objects.requireNonNull(PostgresTestDatabase.migrateJdbc().getDataSource()).getConnection()) {
                other.setAutoCommit(false);
                try (PreparedStatement lock = other.prepareStatement("SELECT id FROM media WHERE id = ? FOR UPDATE")) {
                    lock.setObject(1, media);
                    lock.executeQuery().close();
                }
                Future<HttpResponse<String>> waiting = pool.submit(() -> patch(token, place.toString(),
                        review("null", "{\"photoIds\":[\"" + media + "\"]}")));
                assertThatThrownBy(() -> waiting.get(2, TimeUnit.SECONDS)).as("잠금을 기다려야 한다").isInstanceOf(TimeoutException.class);
                clock.set(NOW.plusSeconds(61));
                other.rollback();
                res = waiting.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
                clock.reset();
            }

            f.assertError(res, 409, "MEDIA_NOT_READY");
            assertThat(row()).isNull();
            assertThat(p.mediaRow(media).get("unattached_expires_at")).isNotNull();
        }

        private List<HttpResponse<String>> concurrently(List<Callable<HttpResponse<String>>> calls) throws Exception {
            ExecutorService pool = Executors.newFixedThreadPool(calls.size());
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
            pool.shutdown();
            return responses;
        }
    }
}
