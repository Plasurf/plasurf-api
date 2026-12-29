package com.plasurf.api.mediaprocessor;

import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.plasurf.api.infra.storage.CloudStorageObjects;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.Counters;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 공용 장소 사진의 업로드 완료 알림. 저장소와 변환의 실패처럼 회원 이미지와 같은 흐름은 StorageEventTest가 확인한다.
 * 기준: plasurf-docs design/data-lifecycle.md "업로드와 변환", "공용 장소 사진", design/data-model.md place_photo_uploads, media_deletion_jobs
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "plasurf.storage.uploads-bucket=" + StorageStub.UPLOADS,
        "plasurf.storage.media-bucket=" + StorageStub.MEDIA,
        "plasurf.media-processor.time-limit=5s"})
@ActiveProfiles("mediaprocessor")
@Import({PostgresTestDatabase.class, FixedTestClock.class, PlacePhotoEventTest.Tool.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("공용 장소 사진의 업로드 완료 알림 처리")
class PlacePhotoEventTest {

    private static final StorageStub storage = new StorageStub();
    private static final FakeImageTool tool = new FakeImageTool();
    private static final long GENERATION = 1700000000000001L;
    private static final byte[] PHOTO = TestImages.png(8, 8);

    @TestConfiguration(proxyBeanMethods = false)
    static class Tool {
        @Bean
        @Primary
        ImageConverter fakeImageConverter() {
            return tool.converter();
        }
    }

    @DynamicPropertySource
    static void storageAddress(DynamicPropertyRegistry registry) {
        registry.add("plasurf.storage.base-url", storage.server::baseUrl);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    FixedTestClock.Adjustable clock;

    @Autowired
    ProcessedMediaRepository media;

    @Autowired
    ProcessedPlacePhotoRepository placePhotos;

    @Autowired
    ProcessorDeletionJobs deletions;

    @Autowired
    CloudStorageObjects objects;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    ConversionFailureMetrics metrics;

    @Autowired
    MeterRegistry meters;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private SocialFixture social;
    private PlaceFixture places;
    private UUID admin;
    private UUID id;
    private String sourceKey;
    private String displayKey;

    /**
     * 처리기의 운영 계정은 이 테이블을 고치지만 로컬의 회원 계정은 읽기만 한다(회원 API가 그래야 한다).
     * 그래서 권한 파일은 두고 이 클래스에서만 주었다가 거둔다.
     */
    @BeforeAll
    static void grantUpdate() {
        assertThat(mayUpdate()).isFalse();
        PostgresTestDatabase.migrateJdbc().execute("GRANT UPDATE ON place_photo_uploads TO " + PostgresTestDatabase.MEMBER_USER);
    }

    @AfterAll
    static void revokeUpdate() {
        PostgresTestDatabase.migrateJdbc().execute("REVOKE UPDATE ON place_photo_uploads FROM " + PostgresTestDatabase.MEMBER_USER);
        assertThat(mayUpdate()).isFalse();
    }

    private static boolean mayUpdate() {
        return PostgresTestDatabase.migrateJdbc().queryForObject("SELECT has_table_privilege(?, 'place_photo_uploads', 'UPDATE')",
                Boolean.class, PostgresTestDatabase.MEMBER_USER);
    }

    @BeforeEach
    void setUp() {
        social = new SocialFixture(port, jdbc, null);
        places = new PlaceFixture(jdbc);
        clear();
        admin = UUID.randomUUID();
        owner.update("INSERT INTO admin_accounts (id, email, password_hash, status, created_at, updated_at, activated_at) "
                + "VALUES (?, ?, 'x', 'ACTIVE', ?, ?, ?)", admin, admin + "@admin.example.com", ts(NOW), ts(NOW), ts(NOW));
        id = UUID.randomUUID();
        sourceKey = "places/" + id;
        displayKey = sourceKey + ".webp";
        owner.update("INSERT INTO place_photo_uploads (id, created_by_admin_id, status, source_storage_key, display_storage_key, "
                        + "upload_expires_at, created_at) VALUES (?, ?, 'PENDING', ?, ?, ?, ?)",
                id, admin, sourceKey, displayKey, ts(NOW.plusSeconds(600)), ts(NOW));
        storage.reset();
        storage.source(sourceKey, GENERATION, PHOTO);
        tool.reset();
    }

    @AfterEach
    void tearDown() {
        tool.reset();
        clock.reset();
        owner.execute("ALTER TABLE media_deletion_jobs DROP CONSTRAINT IF EXISTS test_failure");
        clear();
    }

    private void clear() {
        owner.update("DELETE FROM place_photo_uploads");
        places.clear(social);
    }

    @Test
    @DisplayName("성공하면 204이고 READY가 되며 24시간을 두고, 소유 프로필이 없는 원본 삭제 작업 1건을 등록한다")
    void succeeds() throws Exception {
        assertThat(deliver()).isEqualTo(204);

        assertReady();
        assertJobs(sourceKey);
        assertThat(storage.media.get(displayKey).content()).isEqualTo(FakeImageTool.result());
    }

    /** 회원 이미지의 값(private, no-store)은 StorageEventTest가 확인한다. */
    @Test
    @DisplayName("표시용 파일은 브라우저가 60초까지 다시 쓰도록 private, max-age=60으로 저장한다")
    void storesCacheableFile() throws Exception {
        deliver();

        assertThat(storage.uploadedObjects.get(displayKey)).contains("\"contentType\":\"image/webp\"",
                "\"cacheControl\":\"private, max-age=60\"");
    }

    @ParameterizedTest
    @CsvSource({"fail, PROCESSING_FAILED", "gif, UNSUPPORTED_TYPE", "large, TOO_LARGE"})
    @DisplayName("최종 실패는 FAILED와 코드를 저장하고 두 키를 비우며 원본과 표시용 삭제 작업을 등록한다. 실패 지표는 함께 센다")
    void fails(String cause, String code) throws Exception {
        switch (cause) {
            case "gif" -> storage.source(sourceKey, GENERATION, "GIF89a".getBytes(StandardCharsets.US_ASCII));
            case "large" -> storage.source(sourceKey, GENERATION, new byte[20 * 1024 * 1024 + 1]);
            default -> tool.set(cause);
        }
        double before = Counters.value(meters, "plasurf.media.conversion_failures", "code", code);

        assertThat(deliver()).isEqualTo(204);

        assertFailed(code);
        assertThat(Counters.value(meters, "plasurf.media.conversion_failures", "code", code)).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("업로드 완료 5분 뒤의 알림은 받지 않고 PROCESSING_FAILED다")
    void expired() throws Exception {
        clock.set(NOW.plus(Duration.ofMinutes(5)).plusMillis(1));

        assertThat(deliver()).isEqualTo(204);

        assertFailed("PROCESSING_FAILED");
        assertThat(storage.requests).isEmpty();
    }

    @Test
    @DisplayName("변환하는 사이 5분이 지나면 PROCESSING_FAILED다")
    void expiresDuringConversion() throws Exception {
        storage.during("upload", () -> clock.set(NOW.plus(Duration.ofMinutes(6))));

        assertThat(deliver()).isEqualTo(204);

        assertFailed("PROCESSING_FAILED");
    }

    @Test
    @DisplayName("표시용 키가 빈 PENDING 행은 5분 뒤 FAILED로 끝나고 원본만 등록한다")
    void expiredWithoutDisplayKey() throws Exception {
        owner.update("UPDATE place_photo_uploads SET display_storage_key = NULL WHERE id = ?", id);
        clock.set(NOW.plus(Duration.ofMinutes(5)).plusMillis(1));

        assertThat(deliver()).isEqualTo(204);

        assertThat(row()).containsEntry("status", "FAILED").containsEntry("error_code", "PROCESSING_FAILED");
        assertJobs(sourceKey);
    }

    @Test
    @DisplayName("같은 알림을 두 번 받아도 결과가 같고 원본 삭제 작업은 1건이다")
    void twice() throws Exception {
        assertThat(deliver()).isEqualTo(204);
        assertThat(deliver()).isEqualTo(204);

        assertReady();
        assertJobs(sourceKey);
    }

    @Test
    @DisplayName("두 인스턴스가 함께 반영해도 삭제 작업은 원본 1건이다")
    void settlesTogether() throws Exception {
        ImageProcessingService other = new ImageProcessingService(media, placePhotos, deletions, objects, tool.converter(),
                transactionManager, clock, StorageStub.UPLOADS, StorageStub.MEDIA, Duration.ofSeconds(5), metrics);
        StorageEvent event = new StorageEvent(StorageEvent.Kind.PLACE, id, sourceKey, String.valueOf(GENERATION), NOW);
        CompletableFuture<ImageProcessingService.Response> second;
        CompletableFuture<Integer> first;
        try (HeldLock lock = HeldLock.on("SELECT id FROM place_photo_uploads WHERE id = ? FOR UPDATE", id)) {
            first = CompletableFuture.supplyAsync(() -> {
                try {
                    return deliver();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            second = CompletableFuture.supplyAsync(() -> other.process(event, System.nanoTime()));
            lock.awaitWaiters(2);
            lock.rollback();
        }

        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(204);
        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(ImageProcessingService.Response.DONE);
        assertReady();
        assertJobs(sourceKey);
    }

    @Test
    @DisplayName("저장한 뒤 DB 반영이 실패하면 503이고, 다시 받으면 저장한 파일로 READY가 된다")
    void retriesAfterFailure() throws Exception {
        owner.execute("ALTER TABLE media_deletion_jobs ADD CONSTRAINT test_failure CHECK (false) NOT VALID");

        assertThat(deliver()).isEqualTo(503);

        assertThat(row()).containsEntry("status", "PENDING").containsEntry("source_storage_key", sourceKey);
        owner.execute("ALTER TABLE media_deletion_jobs DROP CONSTRAINT test_failure");
        assertThat(deliver()).isEqualTo(204);
        assertThat(storage.count("stat")).isEqualTo(1);
        assertReady();
        assertJobs(sourceKey);
    }

    @ParameterizedTest
    @ValueSource(strings = {"READY", "ATTACHED"})
    @DisplayName("저장하는 사이 READY, ATTACHED가 되면 이번에 만든 표시용 파일을 등록하지 않는다")
    void keepsUsedFile(String status) throws Exception {
        storage.during("upload", () -> change(status));

        assertThat(deliver()).isEqualTo(204);

        assertThat(row()).containsEntry("status", status);
        assertJobs();
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "DELETING", "REMOVED"})
    @DisplayName("저장하는 사이 FAILED, DELETING이 되거나 행이 없어지면 처음 읽은 표시용 키를 등록한다")
    void queuesOwnFile(String status) throws Exception {
        storage.during("upload", () -> change(status));

        assertThat(deliver()).isEqualTo(204);

        assertJobs(displayKey);
    }

    @Test
    @DisplayName("같은 ID의 회원 이미지가 있어도 places 알림은 장소 사진만 바꾼다")
    void leavesMemberImage() throws Exception {
        insertMemberImage();

        assertThat(deliver()).isEqualTo(204);

        assertReady();
        assertThat(places.mediaRow(id)).containsEntry("status", "PENDING").containsEntry("source_storage_key", "members/" + id);
        assertJobs(sourceKey);
    }

    @Test
    @DisplayName("같은 ID의 장소 사진이 있어도 members 알림은 회원 이미지만 바꾼다")
    void leavesPlacePhoto() throws Exception {
        insertMemberImage();
        storage.source("members/" + id, GENERATION, PHOTO);

        assertThat(deliver("members/" + id)).isEqualTo(204);

        assertThat(places.mediaRow(id)).containsEntry("status", "READY");
        assertThat(row()).containsEntry("status", "PENDING").containsEntry("source_storage_key", sourceKey);
    }

    @ParameterizedTest
    @ValueSource(strings = {"suffix", "child", "uppercase"})
    @DisplayName("places/{uuid}가 아닌 이름은 204이고 저장소를 부르지 않는다")
    void ignoresOtherNames(String variant) throws Exception {
        String name = switch (variant) {
            case "suffix" -> displayKey;
            case "child" -> sourceKey + "/x";
            default -> "places/" + id.toString().toUpperCase(Locale.ROOT);
        };

        assertThat(deliver(name)).isEqualTo(204);

        assertThat(row()).containsEntry("status", "PENDING");
        assertThat(storage.requests).isEmpty();
        assertJobs();
    }

    @Test
    @DisplayName("로그에는 이미지 종류와 ID를 남기고 객체 키는 남기지 않는다")
    void logsKindWithoutKey(CapturedOutput output) throws Exception {
        LogCheck log = LogCheck.fromNow(output);

        deliver();

        log.has("kind=PLACE imageId=" + id).lacks("객체 키", sourceKey);
    }

    /** 연결하거나 정리를 시작한 행은 표시용 키가 비어 있다. */
    private void change(String status) {
        if (status.equals("REMOVED")) {
            owner.update("DELETE FROM place_photo_uploads WHERE id = ?", id);
            return;
        }
        owner.update("UPDATE place_photo_uploads SET status = ?, error_code = ?, display_storage_key = ? WHERE id = ?", status,
                status.equals("FAILED") ? "PROCESSING_FAILED" : null, status.equals("READY") ? displayKey : null, id);
    }

    private void insertMemberImage() {
        String key = "members/" + id;
        jdbc.update("INSERT INTO media (id, owner_profile_id, storage_key, source_storage_key, content_type, size_bytes, status, "
                        + "upload_expires_at, created_at, updated_at) VALUES (?, ?, ?, ?, 'image/jpeg', 999, 'PENDING', ?, ?, ?)",
                id, social.member(), key + ".webp", key, ts(NOW.plusSeconds(600)), ts(NOW), ts(NOW));
    }

    private int deliver() throws Exception {
        return deliver(sourceKey);
    }

    private int deliver(String name) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/events/storage"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(StorageEventTest.envelope(StorageStub.UPLOADS, "OBJECT_FINALIZE", name,
                        String.valueOf(GENERATION), StorageEventTest.data(NOW))))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private Map<String, Object> row() {
        return owner.queryForMap("SELECT * FROM place_photo_uploads WHERE id = ?", id);
    }

    private void assertReady() {
        assertThat(row()).containsEntry("status", "READY").containsEntry("source_storage_key", null)
                .containsEntry("display_storage_key", displayKey).containsEntry("error_code", null)
                .containsEntry("unattached_expires_at", ts(clock.instant().plus(Duration.ofHours(24))));
    }

    private void assertFailed(String code) {
        assertThat(row()).containsEntry("status", "FAILED").containsEntry("error_code", code)
                .containsEntry("source_storage_key", null).containsEntry("display_storage_key", null)
                .containsEntry("unattached_expires_at", null);
        assertJobs(sourceKey, displayKey);
    }

    /** 원본 키는 uploads, 표시용 키는 media 버킷이다(data-model media_deletion_jobs). */
    private String bucketOf(String key) {
        return key.equals(sourceKey) ? "uploads" : "media";
    }

    private void assertJobs(String... keys) {
        assertThat(places.deletionJobs()).extracting(job -> job.get("object_key"), job -> job.get("bucket_code"))
                .containsExactlyInAnyOrder(Arrays.stream(keys).map(key -> tuple(key, bucketOf(key))).toArray(Tuple[]::new));
        assertThat(places.deletionJobs()).allSatisfy(job -> assertThat(job).containsEntry("owner_profile_id", null)
                .containsEntry("status", "QUEUED").containsEntry("attempt_count", 0));
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }
}
