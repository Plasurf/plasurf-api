package com.plasurf.api.media.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import tools.jackson.databind.JsonNode;

/**
 * 회원 이미지 업로드 발급, 처리 상태, 미리보기를 실제 DB와 HTTP로 확인한다. 서명 값 자체는 infra/storage의 단위 테스트가 확인한다.
 * 기준: plasurf-docs design/api/README.md "이미지 업로드 공통 규약", design/api/places-and-records.md "이미지 업로드와 열람",
 *       openapi member/images.yaml, common.yaml UploadTarget (이슈 #134)
 *
 * 주의: 설정은 SignedPlacePhotoResponseTest와 같게 둔다. 같으면 Spring 컨텍스트 하나를 같이 쓴다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "plasurf.place-photo-base-url=",
        "plasurf.storage.media-bucket=test-media",
        "plasurf.storage.uploads-bucket=test-uploads",
        "plasurf.storage.hmac-access-id=test-only-access-id",
        "plasurf.storage.hmac-secret=test-only-hmac-secret-000000000000"})
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("회원 이미지 API")
class MediaControllerTest {

    private static final String JPEG = "{\"contentType\":\"image/jpeg\",\"sizeBytes\":1024}";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    FixedTestClock.Adjustable clock;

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
        clock.reset();
        p.clear(f);
    }

    @ParameterizedTest
    @CsvSource({"image/jpeg, 1", "image/png, 20971520", "image/webp, 1024"})
    @DisplayName("발급은 201이고 PENDING 행과 10분짜리 PUT 주소를 만든다. 주소, 객체 키, 비밀값은 로그에 남지 않는다")
    void issues(String contentType, long size, CapturedOutput output) throws Exception {
        // 초 아래 값이 있는 시각이라야 응답, DB, 서명의 만료가 같은지 볼 수 있다.
        clock.set(NOW.plusMillis(700));

        HttpResponse<String> res = upload("{\"contentType\":\"" + contentType + "\",\"sizeBytes\":" + size + "}");

        assertThat(res.statusCode()).isEqualTo(201);
        f.assertNoStore(res);
        JsonNode body = f.body(res);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("mediaId", "status", "upload");
        assertThat(body.get("status").asString()).isEqualTo("pending");
        UUID id = UUID.fromString(body.get("mediaId").asString());
        JsonNode target = body.get("upload");
        assertThat(target.propertyNames()).containsExactlyInAnyOrder("method", "url", "headers", "expiresAt");
        assertThat(target.get("method").asString()).isEqualTo("PUT");
        assertThat(target.get("headers").propertyNames()).containsExactlyInAnyOrder("Content-Type", "x-goog-content-length-range");
        assertThat(target.get("headers").get("Content-Type").asString()).isEqualTo(contentType);
        assertThat(target.get("headers").get("x-goog-content-length-range").asString()).isEqualTo("1,20971520");
        Instant expiresAt = Instant.parse(target.get("expiresAt").asString());
        assertThat(expiresAt).isEqualTo(NOW.plusSeconds(600));
        String url = target.get("url").asString();
        assertThat(url).startsWith("https://storage.googleapis.com/test-uploads/members/" + id + "?X-Goog-Algorithm=GOOG4-HMAC-SHA256&")
                .contains("&X-Goog-Date=20261211T030000Z&X-Goog-Expires=600&")
                .contains("&X-Goog-SignedHeaders=content-type%3Bhost%3Bx-goog-content-length-range&X-Goog-Signature=");

        Map<String, Object> row = p.mediaRow(id);
        assertThat(row).containsEntry("owner_profile_id", me).containsEntry("storage_key", "members/" + id + ".webp")
                .containsEntry("source_storage_key", "members/" + id).containsEntry("content_type", contentType)
                .containsEntry("size_bytes", size).containsEntry("status", "PENDING");
        assertThat(((Timestamp) row.get("upload_expires_at")).toInstant()).isEqualTo(expiresAt);
        assertThat(row.get("unattached_expires_at")).isNull();
        assertThat(row.get("error_code")).isNull();
        LogCheck.all(output).lacks("서명 값", url.substring(url.indexOf("X-Goog-Signature=") + 17)).lacks("객체 키", "members/" + id)
                .lacks("HMAC 비밀값", "test-only-hmac-secret-000000000000");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "[]", "{}", "{", "{\"contentType\":\"image/jpeg\"}", "{\"sizeBytes\":1}",
        "{\"contentType\":null,\"sizeBytes\":1}", "{\"contentType\":1,\"sizeBytes\":1}",
        "{\"contentType\":\"image/jpeg\",\"sizeBytes\":null}", "{\"contentType\":\"image/jpeg\",\"sizeBytes\":\"1\"}",
        "{\"contentType\":\"image/jpeg\",\"sizeBytes\":1.5}", "{\"contentType\":\"image/jpeg\",\"sizeBytes\":0}",
        "{\"contentType\":\"image/jpeg\",\"sizeBytes\":-1}", "{\"contentType\":\"image/gif\",\"sizeBytes\":0}"
    })
    @DisplayName("필드가 없거나 형식이 다르거나 크기가 1보다 작으면 400 VALIDATION_FAILED이고 행이 없다")
    void rejectsInvalidBody(String body) throws Exception {
        HttpResponse<String> res = upload(body);

        f.assertError(res, 400, "VALIDATION_FAILED");
        assertThat(f.body(res).has("fieldErrors")).isFalse();
        assertThat(count()).isZero();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "image/gif | 1 | contentType:UNSUPPORTED_TYPE",
        "IMAGE/JPEG | 1 | contentType:UNSUPPORTED_TYPE",
        "image/heic | 1 | contentType:UNSUPPORTED_TYPE",
        "image/jpeg | 20971521 | sizeBytes:TOO_LARGE",
        "image/jpeg | 100000000000000000000 | sizeBytes:TOO_LARGE",
        "image/gif | 20971521 | contentType:UNSUPPORTED_TYPE,sizeBytes:TOO_LARGE"
    })
    @DisplayName("받지 않는 형식이나 상한 초과는 400 IMAGE_INVALID와 필드 오류이고 행이 없다")
    void rejectsImage(String contentType, String size, String expected) throws Exception {
        HttpResponse<String> res = upload("{\"contentType\":\"" + contentType + "\",\"sizeBytes\":" + size + "}");

        f.assertError(res, 400, "IMAGE_INVALID");
        assertThat(f.body(res).get("fieldErrors").valueStream()
                .map(e -> e.get("field").asString() + ":" + e.get("code").asString()).toList())
                .containsExactly(expected.split(","));
        assertThat(count()).isZero();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "PENDING | pending",
        "READY | ready",
        "FAILED | failed",
        "DELETING | deleting"
    })
    @DisplayName("상태 조회는 계약의 여섯 필드를 주고 errorCode는 failed, previewPath는 ready에서만 값이 있다")
    void status(String dbStatus, String expected) throws Exception {
        UUID id = p.media(me, dbStatus, null);

        HttpResponse<String> res = get("/media/" + id, me);

        assertStatus(res, id, expected, expected.equals("failed") ? "PROCESSING_FAILED" : null);
        assertThat(f.body(res).get("width").isNull()).isTrue();
        assertThat(f.body(res).get("height").isNull()).isTrue();
    }

    @Test
    @DisplayName("크기가 기록돼 있으면 그대로 준다")
    void statusWithSize() throws Exception {
        UUID id = p.media(me);
        jdbc.update("UPDATE media SET width = 2048, height = 1536 WHERE id = ?", id);

        JsonNode body = f.body(get("/media/" + id, me));

        assertThat(body.get("width").asInt()).isEqualTo(2048);
        assertThat(body.get("height").asInt()).isEqualTo(1536);
    }

    @Test
    @DisplayName("미첨부 기한이 지난 READY는 deleting이고 미리보기는 409다. 기한 직전은 ready다")
    void expired() throws Exception {
        UUID expired = p.media(me, "READY", NOW);
        UUID alive = p.media(me, "READY", NOW.plusSeconds(1));

        assertStatus(get("/media/" + expired, me), expired, "deleting", null);
        f.assertError(get("/media/" + expired + "/preview", me), 409, "MEDIA_NOT_READY");
        assertStatus(get("/media/" + alive, me), alive, "ready", null);
        assertThat(get("/media/" + alive + "/preview", me).statusCode()).isEqualTo(302);
    }

    @Test
    @DisplayName("미리보기는 저장된 표시용 키의 5분짜리 GET 주소로 302다")
    void preview(CapturedOutput output) throws Exception {
        UUID id = p.media(me);

        HttpResponse<String> res = get("/media/" + id + "/preview", me);

        assertThat(res.statusCode()).isEqualTo(302);
        f.assertNoStore(res);
        String location = res.headers().firstValue("Location").orElseThrow();
        assertThat(location).startsWith("https://storage.googleapis.com/test-media/media/" + id + "?X-Goog-Algorithm=GOOG4-HMAC-SHA256&")
                .contains("&X-Goog-Expires=300&X-Goog-SignedHeaders=host&X-Goog-Signature=");
        LogCheck.all(output).lacks("서명 값", location.substring(location.indexOf("X-Goog-Signature=") + 17))
                .lacks("객체 키", "media/" + id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "FAILED", "DELETING"})
    @DisplayName("READY가 아닌 내 이미지의 미리보기는 409 MEDIA_NOT_READY다")
    void previewNotReady(String dbStatus) throws Exception {
        UUID id = p.media(me, dbStatus, null);

        f.assertError(get("/media/" + id + "/preview", me), 409, "MEDIA_NOT_READY");
    }

    @Test
    @DisplayName("없는 ID, 다른 회원, 같은 계정의 다른 프로필의 이미지는 상태와 미리보기가 모두 404다")
    void hidesOthers() throws Exception {
        UUID sibling = f.profile(jdbc.queryForObject("SELECT account_id FROM profiles WHERE id = ?", UUID.class, me), "PUBLIC");

        for (UUID id : new UUID[] {UUID.randomUUID(), p.media(f.member()), p.media(sibling), p.media(sibling, "PENDING", null)}) {
            f.assertError(get("/media/" + id, me), 404, "NOT_FOUND");
            f.assertError(get("/media/" + id + "/preview", me), 404, "NOT_FOUND");
        }
    }

    @Test
    @DisplayName("로그인하지 않으면 401, 삭제된 프로필이면 409이고 발급은 행을 남기지 않는다")
    void requiresMember() throws Exception {
        f.assertError(f.send("POST", "/media/uploads", null, JPEG), 401, "AUTHENTICATION_REQUIRED");
        f.assertError(f.send("GET", "/media/" + UUID.randomUUID(), null, null), 401, "AUTHENTICATION_REQUIRED");
        String token = f.bearer(me);
        f.deleteProfile(me);
        f.assertError(f.send("POST", "/media/uploads", token, JPEG), 409, "PROFILE_UNAVAILABLE");
        assertThat(count()).isZero();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, nickname = NULL, visibility = NULL, deleted_at = now() WHERE id = ? | 409 | PROFILE_UNAVAILABLE",
        "UPDATE accounts SET auth_version = auth_version + 1 WHERE id = (SELECT account_id FROM profiles WHERE id = ?) | 401 | SESSION_UNAVAILABLE"
    })
    @DisplayName("발급이 계정 잠금을 기다리는 사이 프로필이 삭제되거나 세션이 폐기되면 행을 남기지 않는다")
    void rechecksAfterLock(String change, int status, String code) throws Exception {
        String token = f.bearer(me);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (HeldLock held = HeldLock.on(
                "SELECT a.id FROM accounts a JOIN profiles p ON p.account_id = a.id WHERE p.id = ? FOR UPDATE OF a", me)) {
            Future<HttpResponse<String>> waiting = pool.submit(() -> f.send("POST", "/media/uploads", token, JPEG));
            held.awaitWaiters(1);
            assertThat(held.update(change, me)).isEqualTo(1);
            held.commit();

            f.assertError(waiting.get(30, TimeUnit.SECONDS), status, code);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count()).isZero();
    }

    private void assertStatus(HttpResponse<String> res, UUID id, String status, String errorCode) {
        assertThat(res.statusCode()).isEqualTo(200);
        f.assertNoStore(res);
        JsonNode body = f.body(res);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("mediaId", "status", "width", "height", "errorCode", "previewPath");
        assertThat(body.get("mediaId").asString()).isEqualTo(id.toString());
        assertThat(body.get("status").asString()).isEqualTo(status);
        assertThat(body.get("errorCode").isNull() ? null : body.get("errorCode").asString()).isEqualTo(errorCode);
        assertThat(body.get("previewPath").isNull() ? null : body.get("previewPath").asString())
                .isEqualTo(status.equals("ready") ? "/media/" + id + "/preview" : null);
    }

    private HttpResponse<String> upload(String body) throws Exception {
        return f.send("POST", "/media/uploads", f.bearer(me), body);
    }

    private HttpResponse<String> get(String path, UUID profile) throws Exception {
        return f.send("GET", path, f.bearer(profile), null);
    }

    private long count() {
        return jdbc.queryForObject("SELECT count(*) FROM media", Long.class);
    }
}
