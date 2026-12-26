package com.plasurf.api.report.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 신고 접수를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/social.md "신고 접수", "알림 형식과 신고 처리", openapi member/reports.yaml submitReport,
 *       openapi admin/moderation.yaml ReportSnapshot, design/data-model.md reports, report_snapshots,
 *       design/data-lifecycle.md "신고 접수와 증빙 정리"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("신고 접수 API")
class ReportControllerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    FixedTestClock.Adjustable clock;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private SocialFixture f;
    private PlaceFixture p;
    private UUID reporter;
    private UUID owner;
    private UUID place;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        p = new PlaceFixture(jdbc);
        clear();
        reporter = f.member();
        owner = f.member();
        place = p.place("장소");
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        clock.reset();
        clear();
    }

    private void clear() {
        jdbc.update("DELETE FROM reports");
        jdbc.update("DELETE FROM report_snapshots");
        p.clear(f);
    }

    // ---- 대상 준비

    /** 신고 대상 종류. 조회 경로와 스냅샷의 대상 종류를 함께 둔다. */
    enum Type {
        PROFILE("profile", "/profiles/", "PROFILE"),
        POST("post", "/posts/", "POST"),
        REVIEW("review", "/representative-reviews/", "REPRESENTATIVE_REVIEW");

        final String code;
        final String path;
        final String dbValue;

        Type(String code, String path, String dbValue) {
            this.code = code;
            this.path = path;
            this.dbValue = dbValue;
        }
    }

    /** owner의 사진 없는 대상을 버전 3으로 만든다. */
    private UUID target(Type type) {
        return switch (type) {
            case PROFILE -> {
                jdbc.update("UPDATE profiles SET bio = '소개 원문', content_version = 3 WHERE id = ?", owner);
                yield owner;
            }
            case POST -> {
                UUID post = p.post(UUID.randomUUID(), owner, place, NOW);
                jdbc.update("UPDATE posts SET content_version = 3 WHERE id = ?", post);
                yield post;
            }
            case REVIEW -> review("PUBLIC", new BigDecimal("4.5"), "리뷰 원문", List.of());
        };
    }

    private UUID review(String visibility, BigDecimal rating, String text, List<UUID> photos) {
        UUID review = UUID.randomUUID();
        p.record(owner, place).visibility(visibility).review(review, 3, rating, text, photos).insert();
        return review;
    }

    /** owner의 사진이 붙은 대상을 버전 3으로 만든다. */
    private UUID photoTarget(Type type) {
        UUID photo = p.media(owner);
        UUID target = type == Type.REVIEW ? review("PUBLIC", null, "리뷰", List.of(photo)) : target(type);
        if (type == Type.PROFILE) {
            p.profilePhoto(owner, photo);
        } else if (type == Type.POST) {
            jdbc.update("INSERT INTO post_photos (post_id, media_id, position) VALUES (?, ?, 1)", target, photo);
        }
        return target;
    }

    // ---- 요청과 DB 조회

    private HttpResponse<String> send(String method, String path, UUID profile, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path)).timeout(TIMEOUT)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        if (profile != null) {
            builder.header("Authorization", f.bearer(profile));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String json(String type, Object id, String version, String extra) {
        return "{\"targetType\":\"" + type + "\",\"targetId\":\"" + id + "\",\"version\":\"" + version + "\",\"reason\":\"spam\"" + extra + "}";
    }

    private HttpResponse<String> report(UUID by, Type type, UUID target, String version) throws Exception {
        return send("POST", "/reports", by, json(type.code, target, version, ""));
    }

    private JsonNode expect(HttpResponse<String> res, int status) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        f.assertNoStore(res);
        return f.body(res);
    }

    private Future<HttpResponse<String>> async(Callable<HttpResponse<String>> call) {
        return executor.submit(call);
    }

    private static HttpResponse<String> await(Future<HttpResponse<String>> result) throws Exception {
        return result.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private void nothingSaved() {
        assertThat(count("reports")).as("신고").isZero();
        assertThat(count("report_snapshots")).as("스냅샷").isZero();
    }

    private UUID accountOf(UUID profile) {
        return jdbc.queryForObject("SELECT account_id FROM profiles WHERE id = ?", UUID.class, profile);
    }

    private JsonNode payload() {
        return f.json.readTree(jdbc.queryForObject("SELECT payload::text FROM report_snapshots", String.class));
    }

    private static Instant at(Object timestamp) {
        return ((Timestamp) timestamp).toInstant();
    }

    @Nested
    @DisplayName("접수")
    class Submit {

        @ParameterizedTest
        @EnumSource(Type.class)
        @DisplayName("신고와 스냅샷을 함께 저장하고 201로 접수 결과를 돌려준다")
        void createsReport(Type type) throws Exception {
            UUID target = target(type);

            JsonNode body = expect(send("POST", "/reports", reporter, json(type.code, target, "3", ",\"description\":\"  광고\\n문구  \"")), 201);

            assertThat(body.propertyNames()).containsExactlyInAnyOrder("id", "createdAt", "alreadyReported");
            assertThat(body.get("alreadyReported").asBoolean()).isFalse();
            assertThat(Instant.parse(body.get("createdAt").asString())).isEqualTo(NOW);
            Map<String, Object> snapshot = jdbc.queryForMap("SELECT * FROM report_snapshots");
            assertThat(snapshot).containsEntry("target_type", type.dbValue).containsEntry("target_id", target).containsEntry("target_version", 3L);
            assertThat(at(snapshot.get("created_at"))).isEqualTo(NOW);
            Map<String, Object> report = jdbc.queryForMap("SELECT * FROM reports");
            assertThat(report).containsEntry("id", UUID.fromString(body.get("id").asString())).containsEntry("snapshot_id", snapshot.get("id"))
                    .containsEntry("owner_profile_id_at_report", owner).containsEntry("owner_account_id_at_report", accountOf(owner))
                    .containsEntry("reporter_profile_id", reporter).containsEntry("reason_code", "SPAM").containsEntry("description", "광고\n문구");
            assertThat(at(report.get("created_at"))).isEqualTo(NOW);
            assertThat(at(report.get("retain_until"))).isEqualTo(NOW.plus(Duration.ofDays(90)));
        }

        @Test
        @DisplayName("스냅샷 내용의 키는 관리자 응답과 같고, 없는 값은 null로 담는다")
        void storesPayload() throws Exception {
            UUID profile = target(Type.PROFILE);
            expect(report(reporter, Type.PROFILE, profile, "3"), 201);
            assertThat(payload()).isEqualTo(f.json.readTree("{\"schemaVersion\":1,\"photos\":[],\"content\":{\"username\":\""
                    + SocialFixture.username(owner) + "\",\"nickname\":\"닉" + SocialFixture.username(owner) + "\",\"bio\":\"소개 원문\"}}"));
            jdbc.update("DELETE FROM reports");
            jdbc.update("DELETE FROM report_snapshots");

            expect(report(reporter, Type.POST, target(Type.POST), "3"), 201);
            assertThat(payload()).isEqualTo(f.json.readTree("{\"schemaVersion\":1,\"photos\":[],\"content\":{\"placeId\":\"" + place
                    + "\",\"text\":\"게시글\"}}"));
            jdbc.update("DELETE FROM reports");
            jdbc.update("DELETE FROM report_snapshots");

            expect(report(reporter, Type.REVIEW, review("PUBLIC", new BigDecimal("4.5"), null, List.of()), "3"), 201);
            assertThat(payload()).isEqualTo(f.json.readTree("{\"schemaVersion\":1,\"photos\":[],\"content\":{\"placeId\":\"" + place
                    + "\",\"rating\":4.5,\"text\":null}}"));
        }

        @ParameterizedTest
        @CsvSource({"spam,SPAM", "harassment,HARASSMENT", "hate,HATE", "sexualContent,SEXUAL_CONTENT", "impersonation,IMPERSONATION", "other,OTHER"})
        @DisplayName("사유를 DB 값으로 바꿔 저장한다")
        void convertsReason(String reason, String stored) throws Exception {
            expect(send("POST", "/reports", reporter, json("profile", owner, "1", "").replace("spam", reason)), 201);

            assertThat(jdbc.queryForObject("SELECT reason_code FROM reports", String.class)).isEqualTo(stored);
        }

        @Test
        @DisplayName("설명은 정리한 뒤 1,000 코드 포인트까지 받고, 비면 없음으로 저장한다")
        void normalizesDescription() throws Exception {
            String longest = "😀".repeat(1_000);
            expect(send("POST", "/reports", reporter, json("profile", owner, "1", ",\"description\":\" " + longest + " \"")), 201);
            assertThat(longest.equals(jdbc.queryForObject("SELECT description FROM reports", String.class))).as("설명").isTrue();

            expect(send("POST", "/reports", owner, json("profile", reporter, "1", ",\"description\":\" \\n \"")), 201);
            assertThat(jdbc.queryForObject("SELECT description IS NULL FROM reports WHERE reporter_profile_id = ?", Boolean.class, owner)).isTrue();
        }

        @Test
        @DisplayName("같은 프로필이 같은 버전을 다시 신고하면 200으로 기존 신고를 그대로 돌려준다")
        void returnsExisting() throws Exception {
            JsonNode first = expect(send("POST", "/reports", reporter, json("profile", owner, "1", ",\"description\":\"처음\"")), 201);
            Map<String, Object> before = jdbc.queryForMap("SELECT * FROM reports");
            clock.set(NOW.plusSeconds(60));

            JsonNode second = expect(send("POST", "/reports", reporter, json("profile", owner, "1", ",\"description\":\"다음\"").replace("spam", "hate")), 200);

            assertThat(second.get("alreadyReported").asBoolean()).isTrue();
            assertThat(second.get("id")).isEqualTo(first.get("id"));
            assertThat(second.get("createdAt")).isEqualTo(first.get("createdAt"));
            assertThat(jdbc.queryForMap("SELECT * FROM reports")).isEqualTo(before);
        }

        @Test
        @DisplayName("다른 프로필은 같은 스냅샷을 고치지 않고 함께 쓰고, 버전이 바뀌면 새 스냅샷으로 접수한다")
        void sharesSnapshot() throws Exception {
            UUID post = target(Type.POST);
            expect(report(reporter, Type.POST, post, "3"), 201);
            // 저장된 내용이 다시 쓰이지 않는지 보려고 표시를 남긴다.
            jdbc.update("UPDATE report_snapshots SET payload = '{\"mark\":1}'");
            Map<String, Object> before = jdbc.queryForMap("SELECT * FROM report_snapshots");
            clock.set(NOW.plusSeconds(60));

            expect(report(f.member(), Type.POST, post, "3"), 201);

            assertThat(jdbc.queryForMap("SELECT * FROM report_snapshots")).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM reports WHERE snapshot_id = ?", Long.class, before.get("id"))).isEqualTo(2);

            jdbc.update("UPDATE posts SET content_version = 4 WHERE id = ?", post);
            expect(report(reporter, Type.POST, post, "4"), 201);
            assertThat(count("report_snapshots")).isEqualTo(2);
            assertThat(count("reports")).isEqualTo(3);
        }

        @ParameterizedTest
        @EnumSource(Type.class)
        @DisplayName("접수해도 대상, 노출 제한, 알림은 바뀌지 않는다")
        void leavesTargetAlone(Type type) throws Exception {
            UUID target = target(type);
            List<String> before = targets();

            expect(report(reporter, type, target, "3"), 201);

            assertThat(targets()).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Type.class)
        @DisplayName("같은 계정의 다른 프로필은 그 프로필과 그 프로필이 쓴 글, 리뷰를 신고할 수 있다")
        void acceptsSiblingProfile(Type type) throws Exception {
            UUID sibling = f.profile(accountOf(owner), "PUBLIC");

            expect(report(sibling, type, target(type), "3"), 201);
        }

        private List<String> targets() {
            List<String> rows = new ArrayList<>();
            for (String table : List.of("profiles", "posts", "profile_places", "moderation_actions", "notifications")) {
                rows.addAll(jdbc.queryForList("SELECT '" + table + " ' || t::text FROM " + table + " t ORDER BY 1", String.class));
            }
            return rows;
        }

        @Test
        @DisplayName("설명 원문과 스냅샷 내용을 로그에 남기지 않는다")
        void keepsEvidenceOutOfLogs(CapturedOutput output) throws Exception {
            UUID review = target(Type.REVIEW);
            LogCheck logs = LogCheck.fromNow(output);

            expect(send("POST", "/reports", reporter, json("review", review, "3", ",\"description\":\"설명 원문\"")), 201);
            f.assertError(send("POST", "/reports", reporter, json("review", review, "9", ",\"description\":\"설명 원문\"")), 409,
                    "REPORT_CONTENT_CHANGED");
            f.assertError(send("POST", "/reports", reporter, json("review", review, "x", ",\"description\":\"설명 원문\"")), 400, "VALIDATION_FAILED");

            logs.lacks("설명", "설명 원문").lacks("스냅샷 내용", "리뷰 원문");
        }
    }

    @Nested
    @DisplayName("거절")
    class Reject {

        @Test
        @DisplayName("토큰이 없으면 401, 토큰의 프로필이 삭제됐으면 409이고 본문보다 먼저 본다")
        void requiresMember() throws Exception {
            f.assertError(send("POST", "/reports", null, "{}"), 401, "AUTHENTICATION_REQUIRED");

            f.deleteProfile(reporter);
            f.assertError(send("POST", "/reports", reporter, "{}"), 409, "PROFILE_UNAVAILABLE");
            nothingSaved();
        }

        @ParameterizedTest
        @ValueSource(strings = {
            "", "[]", "{}", "{",
            "{\"targetId\":\"ID\",\"version\":\"1\",\"reason\":\"spam\"}",
            "{\"targetType\":\"profile\",\"version\":\"1\",\"reason\":\"spam\"}",
            "{\"targetType\":\"profile\",\"targetId\":\"ID\",\"reason\":\"spam\"}",
            "{\"targetType\":\"profile\",\"targetId\":\"ID\",\"version\":\"1\"}",
            "{\"targetType\":\"PROFILE\",\"targetId\":\"ID\",\"version\":\"1\",\"reason\":\"spam\"}",
            "{\"targetType\":\"profile\",\"targetId\":\"1-1-1-1-1\",\"version\":\"1\",\"reason\":\"spam\"}",
            "{\"targetType\":\"profile\",\"targetId\":\"ID\",\"version\":1,\"reason\":\"spam\"}",
            "{\"targetType\":\"profile\",\"targetId\":\"ID\",\"version\":\"0\",\"reason\":\"spam\"}",
            "{\"targetType\":\"profile\",\"targetId\":\"ID\",\"version\":\"01\",\"reason\":\"spam\"}",
            "{\"targetType\":\"profile\",\"targetId\":\"ID\",\"version\":\"1\",\"reason\":\"SPAM\"}",
            "{\"targetType\":\"profile\",\"targetId\":\"ID\",\"version\":\"1\",\"reason\":\"spam\",\"description\":null}",
            "{\"targetType\":\"profile\",\"targetId\":\"ID\",\"version\":\"1\",\"reason\":\"spam\",\"description\":\"\\u0000\"}"
        })
        @DisplayName("본문 형식이나 값이 틀리면 400이다")
        void rejectsInvalidBody(String body) throws Exception {
            f.assertError(send("POST", "/reports", reporter, body.replace("ID", owner.toString())), 400, "VALIDATION_FAILED");
            f.assertError(send("POST", "/reports", owner, body.replace("ID", owner.toString())), 400, "VALIDATION_FAILED");
            nothingSaved();
        }

        @Test
        @DisplayName("설명이 정리한 뒤 1,001 코드 포인트면 400이고, 대상이 없어도 본문을 먼저 본다")
        void rejectsLongDescription() throws Exception {
            f.assertError(send("POST", "/reports", reporter, json("post", UUID.randomUUID(), "1", ",\"description\":\"" + "가".repeat(1_001) + "\"")),
                    400, "VALIDATION_FAILED");
        }

        @ParameterizedTest
        @EnumSource(Type.class)
        @DisplayName("없는 대상은 404다")
        void rejectsMissing(Type type) throws Exception {
            f.assertError(report(reporter, type, UUID.randomUUID(), "1"), 404, "NOT_FOUND");
        }

        /** 기준: plasurf-docs design/api/social.md "신고 접수"(자기 신고) */
        @ParameterizedTest
        @EnumSource(Type.class)
        @DisplayName("자기 프로필과 자기가 쓴 글, 리뷰는 버전이 틀리거나 사진이 붙어 있어도 403이고 아무것도 저장하지 않는다")
        void rejectsOwnContent(Type type) throws Exception {
            UUID target = target(type);

            f.assertError(report(owner, type, target, "3"), 403, "FORBIDDEN");
            f.assertError(report(owner, type, target, "2"), 403, "FORBIDDEN");
            // 같은 장소에는 기록을 하나 더 만들 수 없다.
            place = p.place("사진 장소");
            f.assertError(report(owner, type, photoTarget(type), "3"), 403, "FORBIDDEN");
            nothingSaved();
        }

        /** 프로필은 뺀다. 토큰의 프로필이 삭제되면 409가 먼저다(requiresMember). */
        @ParameterizedTest
        @CsvSource({"POST", "REVIEW"})
        @DisplayName("삭제한 자기 글과 리뷰는 403이 아니라 404다")
        void hidesOwnDeletedContent(Type type) throws Exception {
            UUID target = target(type);
            jdbc.update("DELETE FROM " + (type == Type.POST ? "posts" : "profile_places"));

            f.assertError(report(owner, type, target, "3"), 404, "NOT_FOUND");
            nothingSaved();
        }

        /** 숨기는 상황마다 조회 API와 신고의 판정이 같은지 함께 본다. 볼 수 없으면 버전이 맞든 틀리든 같은 404다. */
        @ParameterizedTest
        @CsvSource({
            "PROFILE,WITHDRAWN", "PROFILE,RESTRICTED", "PROFILE,DELETED",
            "POST,WITHDRAWN", "POST,RESTRICTED", "POST,CONTENT_RESTRICTED", "POST,BLOCKED", "POST,BLOCKED_BY", "POST,PRIVATE", "POST,DELETED",
            "REVIEW,WITHDRAWN", "REVIEW,RESTRICTED", "REVIEW,CONTENT_RESTRICTED", "REVIEW,BLOCKED", "REVIEW,BLOCKED_BY", "REVIEW,PRIVATE",
            "REVIEW,DELETED", "REVIEW,CLOSE_FRIENDS", "REVIEW,ONLY_ME"
        })
        @DisplayName("조회할 수 없는 대상은 버전과 관계없이 404이고 아무것도 저장하지 않는다")
        void hidesInvisible(Type type, String reason) throws Exception {
            UUID target = target(type);
            switch (reason) {
                case "WITHDRAWN" -> jdbc.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = now(), "
                        + "purge_after = now() WHERE id = ?", accountOf(owner));
                case "RESTRICTED" -> f.restrict(owner, null);
                case "CONTENT_RESTRICTED" -> {
                    if (type == Type.POST) {
                        p.restrictPost(target, owner, null);
                    } else {
                        p.restrictReview(target, owner);
                    }
                }
                case "BLOCKED" -> f.block(reporter, owner);
                case "BLOCKED_BY" -> f.block(owner, reporter);
                case "PRIVATE" -> f.setVisibility(owner, "PRIVATE");
                case "DELETED" -> {
                    if (type == Type.PROFILE) {
                        jdbc.update("UPDATE profiles SET bio = NULL WHERE id = ?", owner);
                        f.deleteProfile(owner);
                    } else {
                        jdbc.update("DELETE FROM " + (type == Type.POST ? "posts" : "profile_places"));
                    }
                }
                default -> jdbc.update("UPDATE profile_places SET visibility = ?", reason.equals("ONLY_ME") ? "PRIVATE" : reason);
            }

            assertThat(send("GET", type.path + target, reporter, null).statusCode()).as("조회 API").isEqualTo(404);
            f.assertError(report(reporter, type, target, "3"), 404, "NOT_FOUND");
            f.assertError(report(reporter, type, target, "2"), 404, "NOT_FOUND");
            nothingSaved();
        }

        @Test
        @DisplayName("비공개 프로필의 글은 팔로워가, 친한 친구 공개 리뷰는 지정된 친구가 신고할 수 있다")
        void acceptsPermittedViewers() throws Exception {
            f.setVisibility(owner, "PRIVATE");
            f.follow(reporter, owner, false);
            f.follow(owner, reporter, true);

            expect(report(reporter, Type.POST, target(Type.POST), "3"), 201);
            expect(report(reporter, Type.REVIEW, review("CLOSE_FRIENDS", null, "리뷰", List.of()), "3"), 201);
        }

        /** 조회가 차단 관계에도 기본 정보와 신고용 version을 준다. 근거: plasurf-docs design/api/profiles.md "다른 프로필 조회" */
        @Test
        @DisplayName("차단 관계의 프로필과 비공개 프로필은 조회할 수 있으므로 받은 버전으로 신고할 수 있다")
        void acceptsBlockedProfile() throws Exception {
            target(Type.PROFILE);
            f.setVisibility(owner, "PRIVATE");
            f.block(owner, reporter);
            String version = expect(send("GET", "/profiles/" + owner, reporter, null), 200).get("version").asString();

            expect(report(reporter, Type.PROFILE, owner, version), 201);
        }

        @ParameterizedTest
        @EnumSource(Type.class)
        @DisplayName("확인한 버전이 지금 버전과 다르면 409이고, 이미 신고한 이전 버전도 같다")
        void rejectsChangedVersion(Type type) throws Exception {
            UUID target = target(type);

            for (String version : List.of("2", "4", "99999999999999999999999")) {
                f.assertError(report(reporter, type, target, version), 409, "REPORT_CONTENT_CHANGED");
            }
            nothingSaved();

            expect(report(reporter, type, target, "3"), 201);
            jdbc.update(switch (type) {
                case PROFILE -> "UPDATE profiles SET content_version = 4 WHERE id = ?";
                case POST -> "UPDATE posts SET content_version = 4 WHERE id = ?";
                case REVIEW -> "UPDATE profile_places SET review_version = 4 WHERE review_id = ?";
            }, target);
            f.assertError(report(reporter, type, target, "3"), 409, "REPORT_CONTENT_CHANGED");
        }

        /**
         * 임시 동작이다. 이미지 작업 때 사진을 관리자 전용 위치로 복사해 증빙에 담는 것으로 바꾼다(2026-12-21 사용자 결정, 이슈 #97).
         * 그때 이 테스트는 201과 복사된 사진 확인으로 바뀐다.
         */
        @ParameterizedTest
        @EnumSource(Type.class)
        @DisplayName("사진이 붙은 대상은 열람과 버전을 확인한 뒤 503으로 거절하고 아무것도 저장하지 않는다")
        void refusesPhotosForNow(Type type) throws Exception {
            UUID target = photoTarget(type);

            f.assertError(report(reporter, type, target, "3"), 503, "SERVICE_UNAVAILABLE");
            f.assertError(report(reporter, type, target, "2"), 409, "REPORT_CONTENT_CHANGED");
            f.restrict(owner, null);
            f.assertError(report(reporter, type, target, "3"), 404, "NOT_FOUND");
            nothingSaved();
        }
    }

    /**
     * 다른 트랜잭션이 잠금을 쥔 채 멈춰 있게 하고(HeldLock), 요청이 실제로 그 잠금을 기다리는지 pg_blocking_pids로 확인한 뒤 커밋한다.
     */
    @Nested
    @DisplayName("동시 요청")
    class Concurrency {

        @Test
        @DisplayName("같은 프로필이 같은 버전을 동시에 두 번 내면 201과 200이고 신고는 한 건이다")
        void sameReporterTwice() throws Exception {
            UUID post = target(Type.POST);
            List<Integer> statuses = new ArrayList<>();
            List<String> ids = new ArrayList<>();

            try (HeldLock held = HeldLock.on("SELECT 1 FROM posts WHERE id = '" + post + "' FOR UPDATE")) {
                List<Future<HttpResponse<String>>> results = List.of(async(() -> report(reporter, Type.POST, post, "3")),
                        async(() -> report(reporter, Type.POST, post, "3")));
                held.awaitWaiters(2);
                held.commit();
                for (Future<HttpResponse<String>> result : results) {
                    HttpResponse<String> res = await(result);
                    statuses.add(res.statusCode());
                    ids.add(f.body(res).get("id").asString());
                }
            }

            assertThat(statuses).containsExactlyInAnyOrder(200, 201);
            assertThat(ids.getFirst()).isEqualTo(ids.getLast());
            assertThat(count("reports")).isEqualTo(1);
            assertThat(count("report_snapshots")).isEqualTo(1);
        }

        @Test
        @DisplayName("다른 프로필의 첫 신고가 먼저 스냅샷을 넣었으면 그 커밋을 기다려 같은 스냅샷을 가리킨다")
        void firstReportsShareSnapshot() throws Exception {
            UUID post = target(Type.POST);
            UUID other = f.member();

            try (HeldLock held = snapshotInProgress(Type.POST, post)) {
                held.execute("INSERT INTO reports SELECT uuidv7(), id, '" + owner + "', '" + accountOf(owner) + "', '" + other
                        + "', 'SPAM', NULL, now(), now() FROM report_snapshots");
                Future<HttpResponse<String>> mine = async(() -> report(reporter, Type.POST, post, "3"));
                held.awaitWaiters(1);
                held.commit();
                expect(await(mine), 201);
            }

            assertThat(count("report_snapshots")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM reports r JOIN report_snapshots s ON s.id = r.snapshot_id", Long.class)).isEqualTo(2);
        }

        @Test
        @DisplayName("연결할 스냅샷을 정리가 먼저 지우면 커밋을 기다렸다가 새로 만든다")
        void recreatesPurgedSnapshot() throws Exception {
            UUID post = target(Type.POST);
            expect(report(reporter, Type.POST, post, "3"), 201);
            jdbc.update("DELETE FROM reports");
            UUID purged = jdbc.queryForObject("SELECT id FROM report_snapshots", UUID.class);

            try (HeldLock held = HeldLock.on("DELETE FROM report_snapshots")) {
                Future<HttpResponse<String>> mine = async(() -> report(reporter, Type.POST, post, "3"));
                held.awaitWaiters(1);
                held.commit();
                expect(await(mine), 201);
            }

            assertThat(jdbc.queryForObject("SELECT id FROM report_snapshots", UUID.class)).isNotEqualTo(purged);
            assertThat(count("reports")).isEqualTo(1);
        }

        /** 스냅샷을 넣고 커밋하지 않은 다른 신고. 이어서 온 신고는 대상을 잠근 채 고유 키에서 기다린다. */
        private HeldLock snapshotInProgress(Type type, UUID target) {
            return HeldLock.on("INSERT INTO report_snapshots VALUES (uuidv7(), '" + type.dbValue + "', '" + target + "', 3, '{}', now())");
        }

        @ParameterizedTest
        @EnumSource(Type.class)
        @DisplayName("대상 수정이 먼저 커밋되면 409다")
        void editFirst(Type type) throws Exception {
            UUID target = target(type);
            String edit = switch (type) {
                case PROFILE -> "UPDATE profiles SET bio = '새 소개', content_version = 4 WHERE id = '" + target + "'";
                case POST -> "UPDATE posts SET body = '새 글', content_version = 4 WHERE id = '" + target + "'";
                case REVIEW -> "UPDATE profile_places SET review = '새 리뷰', review_version = 4 WHERE review_id = '" + target + "'";
            };

            f.assertError(reportAfter(type, target, edit), 409, "REPORT_CONTENT_CHANGED");

            nothingSaved();
        }

        /** 사진을 본문과 다른 문장으로 읽지 않으면, 기다린 뒤에도 사진이 없는 것으로 보고 통과한다. */
        @ParameterizedTest
        @CsvSource({"POST", "REVIEW"})
        @DisplayName("기다리는 사이 붙은 사진도 보고 거절한다")
        void readsPhotosAfterWaiting(Type type) throws Exception {
            UUID target = target(type);
            UUID photo = p.media(owner);
            String attach = type == Type.POST
                    ? "SELECT 1 FROM posts FOR UPDATE; INSERT INTO post_photos (post_id, media_id, position) VALUES ('" + target + "', '" + photo + "', 1)"
                    : "SELECT 1 FROM profile_places FOR UPDATE; INSERT INTO profile_place_photos (profile_place_id, media_id, position) "
                            + "SELECT id, '" + photo + "', 1 FROM profile_places";

            f.assertError(reportAfter(type, target, attach), 503, "SERVICE_UNAVAILABLE");

            nothingSaved();
        }

        /** 각 SQL은 실제 쓰기와 같은 행을 같은 강도로 잠근다(BlockService, ProfileWriteService, FollowService 등). */
        @ParameterizedTest
        @ValueSource(strings = {"DELETE", "BLOCK", "PRIVATE", "UNFOLLOW", "UNFRIEND", "WITHDRAW", "RECORD_PRIVATE"})
        @DisplayName("대상 삭제나 열람을 막는 변경이 먼저 커밋되면 404이고 아무것도 저장하지 않는다")
        void hiddenFirst(String change) throws Exception {
            boolean friendsOnly = change.equals("UNFRIEND");
            UUID review = review(friendsOnly ? "CLOSE_FRIENDS" : "PUBLIC", null, "리뷰", List.of());
            f.follow(owner, reporter, true);
            if (change.equals("UNFOLLOW")) {
                f.setVisibility(owner, "PRIVATE");
                f.follow(reporter, owner, false);
            }
            String sql = switch (change) {
                case "DELETE" -> "UPDATE profile_places SET review_id = NULL, review_version = NULL, review = NULL, review_created_at = NULL, "
                        + "review_updated_at = NULL";
                case "BLOCK" -> "SELECT 1 FROM profiles ORDER BY id FOR NO KEY UPDATE; INSERT INTO profile_blocks "
                        + "(blocker_profile_id, blocked_profile_id, created_at) VALUES ('" + owner + "', '" + reporter + "', now())";
                case "PRIVATE" -> "UPDATE profiles SET visibility = 'PRIVATE' WHERE id = '" + owner + "'";
                case "UNFOLLOW" -> "DELETE FROM follows WHERE follower_profile_id = '" + reporter + "'";
                case "UNFRIEND" -> "UPDATE follows SET close_friend_at = NULL WHERE follower_profile_id = '" + owner + "'";
                case "WITHDRAW" -> "SELECT 1 FROM accounts WHERE id = '" + accountOf(owner) + "' FOR UPDATE; UPDATE accounts SET "
                        + "status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = now(), purge_after = now() WHERE id = '" + accountOf(owner) + "'";
                default -> "UPDATE profile_places SET visibility = 'PRIVATE'";
            };

            f.assertError(reportAfter(Type.REVIEW, review, sql), 404, "NOT_FOUND");

            nothingSaved();
        }

        @Test
        @DisplayName("기다리는 사이 내용이 바뀌고 볼 수 없게 되면 버전이 달라졌다는 것을 드러내지 않고 404다")
        void hidesChangeOfHiddenTarget() throws Exception {
            UUID review = target(Type.REVIEW);

            HttpResponse<String> res = reportAfter(Type.REVIEW, review, "UPDATE profile_places SET visibility = 'PRIVATE', review_version = 4");

            f.assertError(res, 404, "NOT_FOUND");
        }

        @Test
        @DisplayName("기다리는 사이 신고 프로필이 삭제되면 409 PROFILE_UNAVAILABLE이다")
        void reporterDeletedFirst() throws Exception {
            UUID post = target(Type.POST);

            HttpResponse<String> res = reportAfter(Type.POST, post, "UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, "
                    + "nickname = NULL, visibility = NULL, deleted_at = now() WHERE id = '" + reporter + "'");

            f.assertError(res, 409, "PROFILE_UNAVAILABLE");
            nothingSaved();
        }

        /** 변경을 커밋하지 않은 채 신고를 보내, 신고가 그 변경을 기다리게 한 뒤 커밋한다. */
        private HttpResponse<String> reportAfter(Type type, UUID target, String change) throws Exception {
            try (HeldLock held = HeldLock.on(change)) {
                Future<HttpResponse<String>> mine = async(() -> report(reporter, type, target, "3"));
                held.awaitWaiters(1);
                held.commit();
                return await(mine);
            }
        }

        @ParameterizedTest
        @EnumSource(Type.class)
        @DisplayName("신고가 먼저면 수정은 커밋까지 기다렸다가 성공하고, 신고는 이전 버전의 내용으로 남는다")
        void reportFirstThenEdit(Type type) throws Exception {
            UUID target = target(type);
            HttpResponse<String> edited = changeDuringReport(type, target, switch (type) {
                case PROFILE -> () -> send("PATCH", "/me/profile", owner, "{\"bio\":\"새 소개\"}");
                case POST -> () -> send("PATCH", "/posts/" + target, owner, "{\"text\":\"새 글\"}");
                case REVIEW -> () -> send("PATCH", "/me/place-records/" + place, owner,
                        "{\"representativeReview\":{\"text\":\"새 리뷰\"},\"expectedReview\":{\"id\":\"" + target + "\",\"version\":\"3\"}}");
            });

            expect(edited, 200);
            assertThat(jdbc.queryForObject("SELECT target_version FROM report_snapshots", Long.class)).isEqualTo(3);
            assertThat(payload().toString().contains("새 ")).as("스냅샷에 수정한 내용").isFalse();
            assertThat(jdbc.queryForObject(switch (type) {
                case PROFILE -> "SELECT content_version FROM profiles WHERE id = ?";
                case POST -> "SELECT content_version FROM posts WHERE id = ?";
                case REVIEW -> "SELECT review_version FROM profile_places WHERE review_id = ?";
            }, Long.class, target)).isEqualTo(4);
        }

        @ParameterizedTest
        @ValueSource(strings = {"DELETE", "BLOCK", "PRIVATE", "UNFOLLOW", "UNFRIEND"})
        @DisplayName("신고가 먼저면 삭제와 열람을 막는 변경은 신고가 커밋될 때까지 기다렸다가 성공한다")
        void reportFirstThenHide(String change) throws Exception {
            boolean post = change.equals("DELETE");
            UUID target = post ? target(Type.POST) : review(change.equals("UNFRIEND") ? "CLOSE_FRIENDS" : "PUBLIC", null, "리뷰", List.of());
            // 팔로우가 있으면 차단이 팔로우 행에서도 기다려, 프로필 잠금이 빠져도 드러나지 않는다.
            if (change.startsWith("UNF")) {
                f.follow(owner, reporter, true);
                f.follow(reporter, owner, false);
            }

            HttpResponse<String> changed = changeDuringReport(post ? Type.POST : Type.REVIEW, target, switch (change) {
                case "DELETE" -> () -> send("DELETE", "/posts/" + target, owner, null);
                case "BLOCK" -> () -> send("PUT", "/me/blocks/" + reporter, owner, null);
                case "PRIVATE" -> () -> send("PATCH", "/me/profile", owner, "{\"visibility\":\"private\"}");
                case "UNFOLLOW" -> () -> send("DELETE", "/me/follows/" + owner, reporter, null);
                default -> () -> send("DELETE", "/me/close-friends/" + reporter, owner, null);
            });

            assertThat(changed.statusCode()).isBetween(200, 204);
            assertThat(count("reports")).isEqualTo(1);
        }

        /** 신고를 스냅샷 고유 키에서 세워 대상과 관계를 잠근 채 두고, 변경 요청이 그 신고를 기다리는지 본다. */
        private HttpResponse<String> changeDuringReport(Type type, UUID target, Callable<HttpResponse<String>> change)
                throws Exception {
            try (HeldLock held = snapshotInProgress(type, target)) {
                Future<HttpResponse<String>> mine = async(() -> report(reporter, type, target, "3"));
                held.awaitWaiters(1);
                Future<HttpResponse<String>> changing = async(change);
                held.awaitWaiters(2);
                // 되돌리면 신고가 자기 스냅샷을 만든다.
                held.execute("ROLLBACK");
                expect(await(mine), 201);
                return await(changing);
            }
        }

        @Test
        @DisplayName("신고가 커밋될 때까지 대상 소유 계정의 탈퇴 예약은 기다리고 로그인은 기다리지 않는다")
        void holdsOwnerAccount() throws Exception {
            UUID post = target(Type.POST);
            JdbcTemplate other = PostgresTestDatabase.migrateJdbc();
            String account = "SELECT id FROM accounts WHERE id = '" + accountOf(owner) + "' ";

            try (HeldLock held = snapshotInProgress(Type.POST, post)) {
                Future<HttpResponse<String>> mine = async(() -> report(reporter, Type.POST, post, "3"));
                held.awaitWaiters(1);
                assertThatThrownBy(() -> other.queryForList(account + "FOR UPDATE NOWAIT"))
                        .hasMessageContaining("could not obtain lock");
                assertThat(other.queryForList(account + "FOR KEY SHARE NOWAIT")).hasSize(1);
                held.commit();
                expect(await(mine), 201);
            }
        }
    }
}
