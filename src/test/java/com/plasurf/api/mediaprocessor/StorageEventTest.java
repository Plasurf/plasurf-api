package com.plasurf.api.mediaprocessor;

import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.plasurf.api.infra.storage.CloudStorageObjects;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.Counters;
import com.plasurf.api.support.FakeStorageServer;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import com.zaxxer.hikari.HikariDataSource;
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
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 업로드 완료 알림을 받아 처리하는 전체 흐름을 실제 DB와 HTTP로 확인한다. 저장소와 변환 도구만 가짜다.
 * 기준: plasurf-docs design/data-lifecycle.md "업로드와 변환", design/data-model.md media, media_deletion_jobs,
 *       infrastructure/deployment.md "객체 저장소", "이미지 처리기 실행 한도"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "plasurf.storage.uploads-bucket=" + StorageStub.UPLOADS,
        "plasurf.storage.media-bucket=" + StorageStub.MEDIA,
        "plasurf.media-processor.time-limit=5s"})
@ActiveProfiles("mediaprocessor")
@Import({PostgresTestDatabase.class, FixedTestClock.class, StorageEventTest.Tool.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("업로드 완료 알림 처리")
class StorageEventTest {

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
    DataSource dataSource;

    @Autowired
    FixedTestClock.Adjustable clock;

    @Autowired
    ProcessedMediaRepository repository;

    @Autowired
    ProcessedPlacePhotoRepository placePhotos;

    @Autowired
    ProcessorDeletionJobs deletions;

    @Autowired
    CloudStorageObjects objects;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    Environment environment;

    @Autowired
    ConversionFailureMetrics metrics;

    @Autowired
    MeterRegistry meters;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private SocialFixture social;
    private PlaceFixture places;
    private UUID me;
    private UUID id;
    private String sourceKey;
    private String displayKey;

    @BeforeEach
    void setUp() {
        social = new SocialFixture(port, jdbc, null);
        places = new PlaceFixture(jdbc);
        places.clear(social);
        me = social.member();
        id = UUID.randomUUID();
        sourceKey = "members/" + id;
        displayKey = sourceKey + ".webp";
        jdbc.update("INSERT INTO media (id, owner_profile_id, storage_key, source_storage_key, content_type, size_bytes, status, "
                        + "upload_expires_at, created_at, updated_at) VALUES (?, ?, ?, ?, 'image/jpeg', 999, 'PENDING', ?, ?, ?)",
                id, me, displayKey, sourceKey, ts(NOW.plusSeconds(600)), ts(NOW), ts(NOW));
        storage.reset();
        storage.source(sourceKey, GENERATION, PHOTO);
        tool.reset();
    }

    @AfterEach
    void tearDown() {
        tool.reset();
        clock.reset();
        owner.execute("ALTER TABLE media_deletion_jobs DROP CONSTRAINT IF EXISTS test_failure");
        places.clear(social);
    }

    @Test
    @DisplayName("성공하면 204이고 READY가 되며 원본 삭제 작업 1건을 등록한다")
    void succeeds() throws Exception {
        assertThat(deliver()).isEqualTo(204);

        assertReady(FakeImageTool.result().length);
        assertJobs(sourceKey);
        assertThat(storage.media.get(displayKey).content()).isEqualTo(FakeImageTool.result());
    }

    @Test
    @DisplayName("알림의 버전을 지정해 받고, 없을 때만 만들며, 원본 버전과 캐시 설정을 적는다. 기본 주소가 아니면 토큰이 없다")
    void sendsStorageRequests() throws Exception {
        deliver();

        assertThat(storage.requests).extracting(StorageStub.Request::rawPath, StorageStub.Request::query).containsExactly(
                tuple("/storage/v1/b/test-uploads/o/members%2F" + id, "alt=media&generation=" + GENERATION),
                tuple("/upload/storage/v1/b/test-media/o", "uploadType=multipart&ifGenerationMatch=0"));
        assertThat(storage.requests).extracting(StorageStub.Request::authorization).containsOnlyNulls();
        assertThat(storage.uploadedObjects.get(displayKey)).contains("\"contentType\":\"image/webp\"",
                "\"cacheControl\":\"private, no-store\"", "\"sourceGeneration\":\"" + GENERATION + "\"");
    }

    @Nested
    @DisplayName("무시하는 알림은 204이고 아무것도 바꾸지 않는다")
    class Ignored {

        @ParameterizedTest
        @ValueSource(strings = {"", "not json", "[]", "{}", "{\"message\":{}}", "{\"message\":{\"data\":\"%%%\",\"attributes\":{}}}"})
        @DisplayName("형식이 틀린 메시지")
        void malformed(String body) throws Exception {
            assertThat(post(body)).isEqualTo(204);

            assertUntouched();
        }

        @ParameterizedTest
        @CsvSource({"other-bucket, OBJECT_FINALIZE, 1", "test-media, OBJECT_FINALIZE, 1", "test-uploads, OBJECT_DELETE, 1",
            "test-uploads, OBJECT_FINALIZE, x", "test-uploads, OBJECT_FINALIZE, ''"})
        @DisplayName("다른 버킷, 다른 이벤트, 숫자가 아닌 버전")
        void otherAttributes(String bucket, String eventType, String generation) throws Exception {
            assertThat(post(envelope(bucket, eventType, sourceKey, generation, data(NOW)))).isEqualTo(204);

            assertUntouched();
        }

        @ParameterizedTest
        @ValueSource(strings = {"members/%s.webp", "members/%s/x", "members/", "members/1-2-3-4-5", "x/members/%s"})
        @DisplayName("members/{uuid}가 아닌 이름")
        void otherNames(String name) throws Exception {
            assertThat(post(envelope(StorageStub.UPLOADS, "OBJECT_FINALIZE", name.formatted(id), "1", data(NOW)))).isEqualTo(204);

            assertUntouched();
        }

        @ParameterizedTest
        @ValueSource(strings = {"{}", "{\"timeCreated\":\"어제\"}", "x"})
        @DisplayName("업로드 완료 시각을 읽을 수 없는 객체 정보")
        void withoutUploadTime(String data) throws Exception {
            assertThat(post(envelope(StorageStub.UPLOADS, "OBJECT_FINALIZE", sourceKey, "1", data))).isEqualTo(204);

            assertUntouched();
        }

        @Test
        @DisplayName("행이 없는 ID")
        void unknownId() throws Exception {
            String name = "members/" + UUID.randomUUID();

            assertThat(post(envelope(StorageStub.UPLOADS, "OBJECT_FINALIZE", name, "1", data(NOW)))).isEqualTo(204);

            assertUntouched();
        }

        @ParameterizedTest
        @ValueSource(strings = {"READY", "FAILED", "DELETING"})
        @DisplayName("PENDING이 아닌 행")
        void notPending(String status) throws Exception {
            setStatus(status);

            assertThat(deliver()).isEqualTo(204);

            assertThat(row()).containsEntry("status", status);
            assertJobs();
            assertThat(storage.requests).isEmpty();
        }
    }

    @Test
    @DisplayName("업로드 완료부터 5분이 지났으면 받지 않고 FAILED, PROCESSING_FAILED이고 원본과 표시용 키를 함께 등록한다")
    void expired() throws Exception {
        clock.set(NOW.plus(Duration.ofMinutes(5)).plusMillis(1));

        assertThat(deliver()).isEqualTo(204);

        assertFailed("PROCESSING_FAILED");
        assertThat(storage.requests).isEmpty();
    }

    @Test
    @DisplayName("업로드 완료부터 정확히 5분이면 아직 처리한다")
    void atDeadline() throws Exception {
        clock.set(NOW.plus(Duration.ofMinutes(5)));

        assertThat(deliver()).isEqualTo(204);

        assertThat(row()).containsEntry("status", "READY");
    }

    @Test
    @DisplayName("변환하는 사이 5분이 지나면 READY로 바꾸지 않고 FAILED다")
    void expiresDuringConversion() throws Exception {
        storage.during("upload", () -> clock.set(NOW.plus(Duration.ofMinutes(6))));

        assertThat(deliver()).isEqualTo(204);

        assertFailed("PROCESSING_FAILED");
    }

    @Nested
    @DisplayName("검사나 변환의 최종 실패")
    class Rejections {

        @Test
        @DisplayName("변환 도구가 파일을 열지 못하면 PROCESSING_FAILED")
        void toolFails() throws Exception {
            tool.set("fail");

            assertThat(deliver()).isEqualTo(204);

            assertFailed("PROCESSING_FAILED");
        }

        @Test
        @DisplayName("받는 형식이 아니면 UNSUPPORTED_TYPE")
        void unsupported() throws Exception {
            storage.source(sourceKey, GENERATION, "GIF89a".getBytes(StandardCharsets.US_ASCII));

            assertThat(deliver()).isEqualTo(204);

            assertFailed("UNSUPPORTED_TYPE");
        }

        @Test
        @DisplayName("20MiB를 넘으면 TOO_LARGE")
        void tooLarge() throws Exception {
            storage.source(sourceKey, GENERATION, new byte[20 * 1024 * 1024 + 1]);

            assertThat(deliver()).isEqualTo(204);

            assertFailed("TOO_LARGE");
        }

        @Test
        @DisplayName("길이를 알리지 않는 끝없는 본문은 20MiB를 넘는 데서 끊고 TOO_LARGE")
        void endless() throws Exception {
            storage.override("download", storage.server.endlessBody());

            assertThat(deliver()).isEqualTo(204);

            assertFailed("TOO_LARGE");
        }

        @Test
        @DisplayName("변환 도구가 신호로 죽은 것은 최종 실패가 아니라 503이다")
        void killed() throws Exception {
            tool.set("killed");

            assertThat(deliver()).isEqualTo(503);

            assertUntouchedRow();
        }
    }

    @Nested
    @DisplayName("저장소")
    class Storage {

        @Test
        @DisplayName("받는 중 그 버전이 없으면 204이고 상태를 바꾸지 않는다")
        void missingGeneration() throws Exception {
            assertThat(post(envelope(StorageStub.UPLOADS, "OBJECT_FINALIZE", sourceKey, "5", data(NOW)))).isEqualTo(204);

            assertUntouchedRow();
        }

        @ParameterizedTest
        @CsvSource({"download,400", "download,401", "download,403", "download,429", "download,500", "download,503", "download,302",
            "upload,401", "upload,403", "upload,404", "upload,429", "upload,500", "upload,503"})
        @DisplayName("404(받기)와 412(만들기) 말고 실패한 응답은 503이고 상태를 바꾸지 않는다. 다른 주소로 따라가지 않는다")
        void failureStatus(String operation, int status) throws Exception {
            AtomicBoolean followed = new AtomicBoolean();
            storage.override(operation, exchange -> {
                followed.compareAndSet(false, exchange.getRequestURI().getPath().equals("/elsewhere"));
                exchange.getResponseHeaders().set("Location", storage.server.baseUrl() + "/elsewhere");
                FakeStorageServer.respond(status, "storage-secret-body".getBytes(StandardCharsets.UTF_8)).handle(exchange);
            });

            assertThat(deliver()).isEqualTo(503);

            assertUntouchedRow();
            assertThat(followed).isFalse();
        }

        @ParameterizedTest
        @ValueSource(strings = {"download", "upload"})
        @DisplayName("응답 없이 연결이 끊기면 503이다")
        void networkError(String operation) throws Exception {
            storage.override(operation, exchange -> {
            });

            assertThat(deliver()).isEqualTo(503);

            assertUntouchedRow();
        }

        @Test
        @DisplayName("원본을 받는 중에 시간 제한을 넘으면 503이고 소켓을 끊는다")
        void downloadTimeout() throws Exception {
            CompletableFuture<Void> disconnected = new CompletableFuture<>();
            storage.override("download", exchange -> {
                exchange.sendResponseHeaders(200, 0);
                try {
                    for (int i = 0; i < 300; i++) {
                        exchange.getResponseBody().write(new byte[16]);
                        exchange.getResponseBody().flush();
                        Thread.sleep(50);
                    }
                } catch (IOException e) {
                    disconnected.complete(null);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            assertRetriesAtTimeLimit();
            disconnected.get(3, TimeUnit.SECONDS);
        }

        @Test
        @DisplayName("저장의 응답이 시간 제한을 넘으면 503이다")
        void uploadTimeout() throws Exception {
            storage.override("upload", storage.server.hang());

            assertRetriesAtTimeLimit();
        }

        private void assertRetriesAtTimeLimit() throws Exception {
            long started = System.nanoTime();

            assertThat(deliver()).isEqualTo(503);

            assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofSeconds(4), Duration.ofSeconds(9));
            assertUntouchedRow();
        }

        @Test
        @DisplayName("변환이 시간 제한을 넘으면 503이다")
        void conversionTimeout() throws Exception {
            tool.set("hold");
            long started = System.nanoTime();

            assertThat(deliver()).isEqualTo(503);

            assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofSeconds(4), Duration.ofSeconds(9));
            assertUntouchedRow();
        }

        @Test
        @DisplayName("412이고 원본 버전이 같으면 저장된 파일을 덮어쓰지 않고 쓴다. 바이트 수는 저장된 객체의 값이다")
        void reusesSameGeneration() throws Exception {
            byte[] earlier = new byte[77];
            storage.display(displayKey, String.valueOf(GENERATION), earlier);

            assertThat(deliver()).isEqualTo(204);

            assertReady(77);
            assertJobs(sourceKey);
            assertThat(storage.media.get(displayKey).content()).isEqualTo(earlier);
        }

        @ParameterizedTest
        @CsvSource(value = {"1", "null"}, nullValues = "null")
        @DisplayName("412이고 원본 버전이 다르거나 없으면 덮어쓰지 않고 PROCESSING_FAILED")
        void rejectsOtherGeneration(String generation) throws Exception {
            byte[] earlier = new byte[77];
            storage.display(displayKey, generation, earlier);

            assertThat(deliver()).isEqualTo(204);

            assertFailed("PROCESSING_FAILED");
            assertThat(storage.media.get(displayKey).content()).isEqualTo(earlier);
        }

        @ParameterizedTest
        @ValueSource(ints = {404, 500})
        @DisplayName("412 뒤 메타데이터를 읽지 못하면 503이다")
        void statFails(int status) throws Exception {
            storage.display(displayKey, String.valueOf(GENERATION), new byte[1]);
            storage.override("stat", FakeStorageServer.respond(status, new byte[0]));

            assertThat(deliver()).isEqualTo(503);

            assertUntouchedRow();
        }
    }

    @Nested
    @DisplayName("DB")
    class Database {

        @Test
        @DisplayName("저장한 뒤 삭제 작업 등록이 실패하면 상태 전환도 되돌리고 503이다. 다시 받으면 저장한 파일로 READY가 된다")
        void retriesAfterFailure() throws Exception {
            owner.execute("ALTER TABLE media_deletion_jobs ADD CONSTRAINT test_failure CHECK (false) NOT VALID");

            assertThat(deliver()).isEqualTo(503);

            assertUntouchedRow();
            owner.execute("ALTER TABLE media_deletion_jobs DROP CONSTRAINT test_failure");
            assertThat(deliver()).isEqualTo(204);
            assertReady(FakeImageTool.result().length);
            assertJobs(sourceKey);
        }

        @Test
        @DisplayName("행 잠금을 제때 얻지 못하면 10초 안에 503이다")
        void lockTimeout() throws Exception {
            try (HeldLock ignored = HeldLock.on("SELECT id FROM media WHERE id = ? FOR UPDATE", id)) {
                long started = System.nanoTime();

                assertThat(deliver()).isEqualTo(503);

                assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
            }
            assertUntouchedRow();
        }

        @Test
        @DisplayName("받고 바꾸고 저장하는 동안 DB 연결을 잡지 않는다")
        void holdsNoConnection() throws Exception {
            List<Integer> active = new java.util.concurrent.CopyOnWriteArrayList<>();
            var pool = ((HikariDataSource) dataSource).getHikariPoolMXBean();
            storage.during("download", () -> active.add(pool.getActiveConnections()));
            storage.during("upload", () -> active.add(pool.getActiveConnections()));
            tool.set("hold");

            CompletableFuture<Integer> response = deliverAsync();
            tool.awaitStarted();
            active.add(pool.getActiveConnections());
            tool.delete("hold");

            assertThat(response.get(10, TimeUnit.SECONDS)).isEqualTo(204);
            assertThat(active).containsExactly(0, 0, 0);
        }
    }

    @Nested
    @DisplayName("같은 알림이 겹칠 때")
    class Concurrency {

        @Test
        @DisplayName("두 번 받아도 결과와 삭제 작업이 같다")
        void twice() throws Exception {
            assertThat(deliver()).isEqualTo(204);
            assertThat(deliver()).isEqualTo(204);

            assertReady(FakeImageTool.result().length);
            assertJobs(sourceKey);
        }

        @Test
        @DisplayName("처리 중에 온 알림은 원본을 받지 않고 503이고, 다시 받으면 204다")
        void busy() throws Exception {
            tool.set("hold");
            CompletableFuture<Integer> first = deliverAsync();
            tool.awaitStarted();

            assertThat(deliver()).isEqualTo(503);

            assertThat(storage.count("download")).isEqualTo(1);
            tool.delete("hold");
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(204);
            assertThat(deliver()).isEqualTo(204);
            assertJobs(sourceKey);
        }

        /** 시도 A가 저장하고, B가 412로 그 파일을 재사용해 READY로 만든 뒤 A가 잠근다. */
        @Test
        @DisplayName("다른 시도가 이번에 만든 파일로 READY를 만들었으면 표시용 키를 삭제 작업에 넣지 않는다")
        void keepsFileUsedByAnotherAttempt() throws Exception {
            ImageProcessingService other = anotherInstance();
            AtomicReference<ImageProcessingService.Response> second = new AtomicReference<>();
            storage.during("upload", () -> second.set(other.process(finalized(), System.nanoTime())));

            assertThat(deliver()).isEqualTo(204);

            assertThat(second.get()).isEqualTo(ImageProcessingService.Response.DONE);
            assertThat(storage.count("upload")).isEqualTo(2);
            assertReady(FakeImageTool.result().length);
            assertJobs(sourceKey);
        }

        @Test
        @DisplayName("두 인스턴스가 함께 반영해도 삭제 작업은 원본 1건이다")
        void settlesTogether() throws Exception {
            ImageProcessingService other = anotherInstance();
            CompletableFuture<ImageProcessingService.Response> second;
            CompletableFuture<Integer> first;
            try (HeldLock lock = HeldLock.on("SELECT id FROM media WHERE id = ? FOR UPDATE", id)) {
                first = deliverAsync();
                second = CompletableFuture.supplyAsync(() -> other.process(finalized(), System.nanoTime()));
                lock.awaitWaiters(2);
                lock.rollback();
            }

            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(204);
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(ImageProcessingService.Response.DONE);
            assertReady(FakeImageTool.result().length);
            assertJobs(sourceKey);
        }

        @ParameterizedTest
        @ValueSource(strings = {"FAILED", "DELETING", "REMOVED"})
        @DisplayName("저장하는 사이 FAILED, DELETING이 되거나 행이 없어지면 이번에 만든 표시용 파일만 등록한다")
        void queuesOwnFile(String change) throws Exception {
            storage.during("upload", () -> change(change));

            assertThat(deliver()).isEqualTo(204);

            assertJobs(displayKey);
        }

        @ParameterizedTest
        @ValueSource(strings = {"FAILED", "DELETING", "REMOVED"})
        @DisplayName("다른 시도가 만든 파일을 확인한 사이 그렇게 바뀌면 아무것도 등록하지 않는다")
        void leavesOthersFile(String change) throws Exception {
            storage.display(displayKey, String.valueOf(GENERATION), new byte[1]);
            storage.override("stat", exchange -> {
                change(change);
                FakeStorageServer.respond(200, ("{\"size\":\"1\",\"metadata\":{\"sourceGeneration\":\"" + GENERATION + "\"}}")
                        .getBytes(StandardCharsets.UTF_8)).handle(exchange);
            });

            assertThat(deliver()).isEqualTo(204);

            assertJobs();
        }

        /**
         * 프로필 삭제는 프로필 행을 FOR UPDATE로 잡은 뒤 READY 이미지를 잠근다. 반영은 PENDING 행을 잠근 채 삭제 작업의 FK로 프로필 행을 기다린다.
         * 근거: plasurf-docs design/data-model.md media("프로필 삭제는 ... 소유 미디어 행(ID 오름차순)을 잠근다")
         */
        @Test
        @DisplayName("변환 중에 프로필을 삭제해도 서로 기다리지 않는다")
        void profileDeletion() throws Exception {
            CompletableFuture<Integer> response;
            try (HeldLock deletion = HeldLock.on("SELECT id FROM profiles WHERE id = ? FOR UPDATE", me)) {
                response = deliverAsync();
                deletion.awaitWaiters(1);
                deletion.execute("SELECT id FROM media WHERE owner_profile_id = ? AND status = 'READY' ORDER BY id FOR NO KEY UPDATE", me);
                deletion.execute("UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, nickname = NULL, "
                        + "visibility = NULL, deleted_at = now() WHERE id = ?", me);
                deletion.commit();
            }

            assertThat(response.get(10, TimeUnit.SECONDS)).isEqualTo(204);
            assertThat(row()).containsEntry("status", "READY");
            assertJobs(sourceKey);
        }
    }

    @Test
    @DisplayName("로그에는 객체 이름, 응답 본문, 예외 메시지가 없고 토큰 요청 로그는 꺼져 있다")
    void logsNoSecrets(CapturedOutput output) throws Exception {
        LogCheck log = LogCheck.fromNow(output);
        post(envelope(StorageStub.UPLOADS, "OBJECT_FINALIZE", "places/secret-object-name", "1", data(NOW)));
        storage.override("upload", FakeStorageServer.respond(500, "storage-secret-body".getBytes(StandardCharsets.UTF_8)));
        deliver();
        storage.reset();
        storage.source(sourceKey, GENERATION, PHOTO);
        owner.execute("ALTER TABLE media_deletion_jobs ADD CONSTRAINT test_failure CHECK (false) NOT VALID");
        deliver();
        owner.execute("ALTER TABLE media_deletion_jobs DROP CONSTRAINT test_failure");
        deliver();

        log.lacks("객체 이름", "secret-object-name").lacks("객체 키", sourceKey).lacks("응답 본문", "storage-secret-body")
                .lacks("예외 메시지", "test_failure").has(id.toString());
        assertThat(environment.getProperty("logging.level.com.google.api.client.http")).isEqualTo("OFF");
    }

    @Nested
    @DisplayName("변환 실패 지표")
    class FailureMetric {

        @Test
        @DisplayName("FAILED를 커밋하면 그 코드로 한 번 센다. 다시 받은 알림은 세지 않는다")
        void countsCommittedFailure() throws Exception {
            storage.display(displayKey, "1", new byte[1]);
            double before = failures("PROCESSING_FAILED");
            double othersBefore = failures("UNSUPPORTED_TYPE") + failures("TOO_LARGE");

            assertThat(deliver()).isEqualTo(204);
            assertThat(deliver()).isEqualTo(204);

            assertThat(failures("PROCESSING_FAILED")).isEqualTo(before + 1);
            assertThat(failures("UNSUPPORTED_TYPE") + failures("TOO_LARGE")).isEqualTo(othersBefore);
        }

        @Test
        @DisplayName("READY와 다시 받는 알림은 세지 않는다")
        void skipsReadyAndRetry() throws Exception {
            double before = allFailures();
            storage.override("upload", FakeStorageServer.respond(500, new byte[0]));

            assertThat(deliver()).isEqualTo(503);
            storage.reset();
            storage.source(sourceKey, GENERATION, PHOTO);
            assertThat(deliver()).isEqualTo(204);

            assertReady(FakeImageTool.result().length);
            assertThat(allFailures()).isEqualTo(before);
        }

        @Test
        @DisplayName("그 사이 다른 쪽이 끝내 바꾸지 않은 행은 세지 않는다")
        void skipsSettledByOthers() throws Exception {
            storage.display(displayKey, "1", new byte[1]);
            storage.override("stat", exchange -> {
                change("FAILED");
                FakeStorageServer.respond(200, "{\"size\":\"1\"}".getBytes(StandardCharsets.UTF_8)).handle(exchange);
            });
            double before = allFailures();

            assertThat(deliver()).isEqualTo(204);

            assertThat(allFailures()).isEqualTo(before);
        }

        /** 문장은 모두 성공하고 커밋에서만 실패하게 한다. 그래야 커밋 전에 세면 드러난다. */
        @Test
        @DisplayName("FAILED를 커밋하지 못하면 세지 않는다")
        void skipsRolledBack() throws Exception {
            storage.display(displayKey, "1", new byte[1]);
            owner.execute("CREATE FUNCTION test_commit_failure() RETURNS trigger LANGUAGE plpgsql "
                    + "AS $$ BEGIN RAISE EXCEPTION 'test_commit_failure'; END $$");
            owner.execute("CREATE CONSTRAINT TRIGGER test_commit_failure AFTER INSERT ON media_deletion_jobs "
                    + "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION test_commit_failure()");
            double before = allFailures();
            try {
                assertThat(deliver()).isEqualTo(503);

                assertUntouchedRow();
                assertThat(allFailures()).isEqualTo(before);
            } finally {
                owner.execute("DROP FUNCTION test_commit_failure() CASCADE");
            }
        }

        private double failures(String code) {
            return Counters.value(meters, "plasurf.media.conversion_failures", "code", code);
        }

        private double allFailures() {
            return failures("UNSUPPORTED_TYPE") + failures("TOO_LARGE") + failures("PROCESSING_FAILED");
        }
    }

    @Test
    @DisplayName("처리기에는 회원 API 업무 지표가 없다")
    void hasNoMemberMetrics() {
        assertThat(meters.getMeters()).extracting(meter -> meter.getId().getName())
                .filteredOn(name -> name.startsWith("plasurf."))
                .isNotEmpty()
                .containsOnly("plasurf.media.conversion_failures");
    }

    private ImageProcessingService anotherInstance() {
        return new ImageProcessingService(repository, placePhotos, deletions, objects, tool.converter(), transactionManager, clock,
                StorageStub.UPLOADS, StorageStub.MEDIA, Duration.ofSeconds(5), metrics);
    }

    private StorageEvent finalized() {
        return new StorageEvent(StorageEvent.Kind.MEMBER, id, sourceKey, String.valueOf(GENERATION), NOW);
    }

    private void change(String change) {
        if (change.equals("REMOVED")) {
            owner.update("DELETE FROM media WHERE id = ?", id);
        } else {
            setStatus(change);
        }
    }

    private void setStatus(String status) {
        owner.update("UPDATE media SET status = ?, error_code = ? WHERE id = ?", status,
                status.equals("FAILED") ? "PROCESSING_FAILED" : null, id);
    }

    private int deliver() throws Exception {
        return post(envelope(StorageStub.UPLOADS, "OBJECT_FINALIZE", sourceKey, String.valueOf(GENERATION), data(NOW)));
    }

    private CompletableFuture<Integer> deliverAsync() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return deliver();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
    }

    private int post(String body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/events/storage"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    static String data(Instant uploadedAt) {
        return "{\"kind\":\"storage#object\",\"timeCreated\":\"" + uploadedAt + "\"}";
    }

    /** Pub/Sub 푸시 봉투. payload_format은 JSON_API_V1이다. */
    static String envelope(String bucket, String eventType, String name, String generation, String data) {
        return "{\"message\":{\"attributes\":{\"bucketId\":\"" + bucket + "\",\"eventType\":\"" + eventType + "\",\"objectId\":\"" + name
                + "\",\"objectGeneration\":\"" + generation + "\"},\"data\":\""
                + Base64.getEncoder().encodeToString(data.getBytes(StandardCharsets.UTF_8))
                + "\",\"messageId\":\"1\"},\"subscription\":\"projects/p/subscriptions/s\"}";
    }

    private Map<String, Object> row() {
        return places.mediaRow(id);
    }

    private void assertReady(long size) {
        assertThat(row()).containsEntry("status", "READY").containsEntry("content_type", "image/webp").containsEntry("size_bytes", size)
                .containsEntry("width", FakeImageTool.WIDTH).containsEntry("height", FakeImageTool.HEIGHT)
                .containsEntry("source_storage_key", null).containsEntry("error_code", null)
                .containsEntry("unattached_expires_at", ts(clock.instant().plus(Duration.ofHours(24))))
                .containsEntry("updated_at", ts(clock.instant()));
    }

    private void assertFailed(String code) {
        assertThat(row()).containsEntry("status", "FAILED").containsEntry("error_code", code)
                .containsEntry("source_storage_key", null).containsEntry("unattached_expires_at", null);
        assertJobs(sourceKey, displayKey);
    }

    private void assertUntouchedRow() {
        assertThat(row()).containsEntry("status", "PENDING").containsEntry("source_storage_key", sourceKey);
        assertJobs();
    }

    private void assertUntouched() {
        assertUntouchedRow();
        assertThat(storage.requests).isEmpty();
    }

    /** 원본 키는 uploads, 표시용 키는 media 버킷이다(data-model media_deletion_jobs). */
    private String bucketOf(String key) {
        return key.equals(sourceKey) ? "uploads" : "media";
    }

    private void assertJobs(String... keys) {
        assertThat(places.deletionJobs()).extracting(job -> job.get("object_key"), job -> job.get("bucket_code"))
                .containsExactly(Arrays.stream(keys).map(key -> tuple(key, bucketOf(key))).toArray(Tuple[]::new));
        assertThat(places.deletionJobs()).allSatisfy(job -> assertThat(job).containsEntry("owner_profile_id", me)
                .containsEntry("status", "QUEUED").containsEntry("attempt_count", 0));
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }
}
