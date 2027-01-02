package com.plasurf.api.report.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.infra.storage.EvidencePhotos;
import com.plasurf.api.record.controller.PlaceFixture;
import com.plasurf.api.report.entity.ReportReason;
import com.plasurf.api.report.entity.ReportSubmission;
import com.plasurf.api.report.entity.ReportTargetType;
import com.plasurf.api.report.repository.ReportRepository;
import com.plasurf.api.report.repository.ReportTargetReader;
import com.plasurf.api.report.service.ReportService;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FakeStorageServer;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import com.sun.net.httpserver.HttpExchange;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 사진이 붙은 대상의 신고를 실제 DB와 HTTP, 가짜 저장소로 확인한다. 저장소의 복사 요청을 붙잡아 두고 그 사이의 변경을 만든다.
 * 기준: plasurf-docs design/data-lifecycle.md "신고 접수와 증빙 정리", design/data-model.md "증빙 payload v1", media_deletion_jobs,
 *       design/api/social.md "신고 접수"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("사진이 붙은 대상의 신고")
class ReportPhotoTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final FakeStorageServer SERVER = new FakeStorageServer();

    /** 저장소가 받은 복사 요청. generation이 null이면 실패로 답했거나 아직 답하지 않았다. */
    private record Copy(String source, String key, String generation) {
    }

    /** 삭제 작업 */
    private record Job(UUID owner, String bucket, String key, String version, String status) {
    }

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    @Autowired
    FixedTestClock.Adjustable clock;

    @Autowired
    HikariDataSource pool;

    private final JdbcTemplate schemaOwner = PostgresTestDatabase.migrateJdbc();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final List<Copy> copies = Collections.synchronizedList(new ArrayList<>());
    private final Semaphore arrived = new Semaphore(0);
    private SocialFixture f;
    private PlaceFixture p;
    private UUID reporter;
    private UUID owner;
    private UUID place;
    /** photoTarget이 붙인 사진의 storage_key. 표시 순서 */
    private List<String> sources;

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("plasurf.storage.base-url", SERVER::baseUrl);
        registry.add("plasurf.storage.media-bucket", () -> "media");
        registry.add("plasurf.storage.evidence-bucket", () -> "evidence");
    }

    @AfterAll
    static void stopServer() {
        SERVER.close();
    }

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        p = new PlaceFixture(jdbc);
        clear();
        reporter = f.member();
        owner = f.member();
        place = p.place("장소");
        SERVER.behave(copying(null, 0));
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        clock.reset();
        schemaOwner.execute("DROP FUNCTION IF EXISTS test_break() CASCADE");
        clear();
    }

    private void clear() {
        jdbc.update("DELETE FROM reports");
        jdbc.update("DELETE FROM report_snapshots");
        p.clear(f);
    }

    // ---- 저장소

    /**
     * 복사 요청에 답한다.
     *
     * @param gate 있으면 열릴 때까지 답하지 않는다
     * @param failAt 이 순번의 요청에 500으로 답한다. 0이면 모두 성공한다
     */
    private FakeStorageServer.Behavior copying(CountDownLatch gate, int failAt) {
        AtomicInteger requests = new AtomicInteger();
        return exchange -> {
            int order = requests.incrementAndGet();
            arrived.release();
            if (gate != null) {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            String generation = order == failAt ? null : Integer.toString(1000 + order);
            remember(exchange, generation);
            FakeStorageServer.respond(generation == null ? 500 : 200, generation == null ? new byte[0]
                    : ("{\"done\":true,\"resource\":{\"generation\":\"" + generation + "\"}}").getBytes(StandardCharsets.UTF_8)).handle(exchange);
        };
    }

    private void remember(HttpExchange exchange, String generation) throws IOException {
        String[] parts = exchange.getRequestURI().getRawPath().split("/");
        assertThat(parts).hasSize(12);
        assertThat(parts[4] + " " + parts[9]).isEqualTo("media evidence");
        copies.add(new Copy(URLDecoder.decode(parts[6], StandardCharsets.UTF_8), URLDecoder.decode(parts[11], StandardCharsets.UTF_8), generation));
    }

    private void awaitCopying(int requests) throws InterruptedException {
        assertThat(arrived.tryAcquire(requests, 10, TimeUnit.SECONDS)).as("저장소에 도착한 복사 요청 " + requests + "개").isTrue();
    }

    // ---- 대상과 요청

    /** owner의 사진이 붙은 대상을 버전 3으로 만든다. 연결 행은 표시 순서와 반대로 넣어, 순번으로 정렬하지 않으면 드러나게 한다. */
    private UUID photoTarget(ReportTargetType type, int count) {
        List<UUID> photos = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            photos.add(p.media(owner));
        }
        sources = photos.stream().map(photo -> jdbc.queryForObject("SELECT storage_key FROM media WHERE id = ?", String.class, photo)).toList();
        return switch (type) {
            case PROFILE -> {
                p.profilePhoto(owner, photos.getFirst());
                jdbc.update("UPDATE profiles SET content_version = 3 WHERE id = ?", owner);
                yield owner;
            }
            case POST -> {
                UUID post = p.post(UUID.randomUUID(), owner, place, NOW);
                jdbc.update("UPDATE posts SET content_version = 3 WHERE id = ?", post);
                for (int i = count; i > 0; i--) {
                    jdbc.update("INSERT INTO post_photos (post_id, media_id, position) VALUES (?, ?, ?)", post, photos.get(i - 1), i);
                }
                yield post;
            }
            case REVIEW -> {
                UUID review = UUID.randomUUID();
                UUID row = p.record(owner, place).review(review, 3, null, "리뷰 원문", List.of()).insert();
                for (int i = count; i > 0; i--) {
                    jdbc.update("INSERT INTO profile_place_photos (profile_place_id, media_id, position) VALUES (?, ?, ?)", row, photos.get(i - 1), i);
                }
                yield review;
            }
        };
    }

    private HttpResponse<String> send(String method, String path, UUID profile, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path)).timeout(TIMEOUT)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json").header("Authorization", f.bearer(profile)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> report(UUID by, ReportTargetType type, UUID target, String version) throws Exception {
        return send("POST", "/reports", by, "{\"targetType\":\"" + type.name().toLowerCase(Locale.ROOT) + "\",\"targetId\":\"" + target
                + "\",\"version\":\"" + version + "\",\"reason\":\"spam\"}");
    }

    private Future<HttpResponse<String>> reportLater(UUID by, ReportTargetType type, UUID target) {
        return executor.submit(() -> report(by, type, target, "3"));
    }

    private static HttpResponse<String> await(Future<HttpResponse<String>> result) throws Exception {
        return result.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }

    private static void expect(HttpResponse<String> res, int status) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
    }

    // ---- DB 조회

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private void nothingSaved() {
        assertThat(count("reports")).as("신고").isZero();
        assertThat(count("report_snapshots")).as("스냅샷").isZero();
    }

    /** 스냅샷 하나에 저장된 사진 */
    private List<Job> savedPhotos() {
        JsonNode payload = f.json.readTree(jdbc.queryForObject("SELECT payload::text FROM report_snapshots", String.class));
        List<Job> saved = new ArrayList<>();
        for (JsonNode photo : payload.get("photos")) {
            assertThat(photo.propertyNames()).containsExactlyInAnyOrder("id", "objectKey", "objectVersion");
            String key = photo.get("objectKey").asString();
            assertThat(key).endsWith("/" + UUID.fromString(photo.get("id").asString()) + ".webp");
            saved.add(queued(key, photo.get("objectVersion").asString()));
        }
        return saved;
    }

    private static Job queued(String key, String version) {
        return new Job(null, "evidence", key, version, "QUEUED");
    }

    /** 증빙 사본의 삭제 작업. 사진을 뗀 회원 이미지의 삭제 작업(소유 프로필이 있다)은 뺀다. */
    private List<Job> evidenceJobs() {
        return jdbc.query("SELECT owner_profile_id, bucket_code, object_key, object_version, status FROM media_deletion_jobs "
                + "WHERE owner_profile_id IS NULL OR object_key LIKE 'reports/%' ORDER BY created_at, id",
                (rs, row) -> new Job(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)));
    }

    /** 저장소에 요청한 사본이 하나도 빠지지 않고 등록됐는지. 원본의 키는 없어야 한다. */
    private void allCopiesQueued() {
        assertThat(evidenceJobs()).containsExactlyInAnyOrderElementsOf(copies.stream().map(copy -> queued(copy.key(), copy.generation())).toList());
    }

    // ---- 접수

    @ParameterizedTest
    @CsvSource({"PROFILE,1", "POST,10", "REVIEW,10"})
    @DisplayName("사진을 복사해 표시 순서대로 스냅샷에 담고 201로 접수한다")
    void copiesPhotos(ReportTargetType type, int count) throws Exception {
        UUID target = photoTarget(type, count);

        expect(report(reporter, type, target, "3"), 201);

        assertThat(copies).extracting(Copy::source).containsExactlyElementsOf(sources);
        assertThat(savedPhotos()).containsExactlyElementsOf(copies.stream().map(copy -> queued(copy.key(), copy.generation())).toList());
        assertThat(count("reports")).isEqualTo(1);
        assertThat(evidenceJobs()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(ReportTargetType.class)
    @DisplayName("같은 버전의 스냅샷이 있으면 복사하지 않고 같은 사진을 쓴다. 다른 사람은 201, 같은 사람은 200이다")
    void reusesPhotos(ReportTargetType type) throws Exception {
        UUID target = photoTarget(type, 1);
        expect(report(reporter, type, target, "3"), 201);
        List<Job> saved = savedPhotos();

        expect(report(f.member(), type, target, "3"), 201);
        expect(report(reporter, type, target, "3"), 200);

        assertThat(copies).hasSize(1);
        assertThat(savedPhotos()).isEqualTo(saved);
        assertThat(count("reports")).isEqualTo(2);
        assertThat(evidenceJobs()).isEmpty();
    }

    /** 재사용할 스냅샷을 잠그지 않고 읽으면, 지워지는 중인 스냅샷에 신고를 붙이려다 실패한다. */
    @Test
    @DisplayName("재사용할 스냅샷을 정리가 먼저 지우면 커밋을 기다렸다가 사진을 새로 복사한다")
    void copiesAgainAfterPurge() throws Exception {
        UUID post = photoTarget(ReportTargetType.POST, 1);
        expect(report(reporter, ReportTargetType.POST, post, "3"), 201);
        jdbc.update("DELETE FROM reports");
        Job purged = savedPhotos().getFirst();

        try (HeldLock held = HeldLock.on("DELETE FROM report_snapshots")) {
            Future<HttpResponse<String>> mine = reportLater(reporter, ReportTargetType.POST, post);
            held.awaitWaiters(1);
            held.commit();
            expect(await(mine), 201);
        }

        assertThat(copies).hasSize(2);
        assertThat(savedPhotos()).hasSize(1).doesNotContain(purged);
        assertThat(evidenceJobs()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(ReportTargetType.class)
    @DisplayName("볼 수 없는 대상, 자기 대상, 바뀐 버전은 복사하기 전에 거절한다")
    void rejectsBeforeCopying(ReportTargetType type) throws Exception {
        UUID target = photoTarget(type, 1);

        f.assertError(report(owner, type, target, "2"), 403, "FORBIDDEN");
        f.assertError(report(reporter, type, target, "2"), 409, "REPORT_CONTENT_CHANGED");
        f.restrict(owner, null);
        f.assertError(report(reporter, type, target, "2"), 404, "NOT_FOUND");

        assertThat(copies).isEmpty();
        nothingSaved();
    }

    @Test
    @DisplayName("복사하는 동안 DB 연결을 빌리지 않고 계정, 프로필, 대상 행을 잠그지 않는다")
    void holdsNothingWhileCopying() throws Exception {
        UUID post = photoTarget(ReportTargetType.POST, 1);
        CountDownLatch gate = new CountDownLatch(1);
        SERVER.behave(copying(gate, 0));
        Future<HttpResponse<String>> mine = reportLater(reporter, ReportTargetType.POST, post);
        awaitCopying(1);

        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
        for (String table : List.of("accounts", "profiles", "posts", "post_photos", "media")) {
            assertThat(schemaOwner.queryForList("SELECT 1 FROM " + table + " FOR UPDATE NOWAIT")).as(table).isNotEmpty();
        }

        gate.countDown();
        expect(await(mine), 201);
    }

    // ---- 복사하는 사이의 변경

    /** 사진을 바꾼다. 세 종류 모두 버전이 올라야, 이미 있는 스냅샷이나 방금 복사한 사진이 새 내용에 붙지 않는다. */
    @ParameterizedTest
    @EnumSource(ReportTargetType.class)
    @DisplayName("복사하는 동안 사진이 바뀌면 409이고 사본을 모두 삭제 작업에 등록한다")
    void photoChangedWhileCopying(ReportTargetType type) throws Exception {
        UUID target = photoTarget(type, type == ReportTargetType.PROFILE ? 1 : 2);
        String[] ids = sources.stream().map(key -> "\"" + key.substring("media/".length()) + "\"").toArray(String[]::new);

        HttpResponse<String> res = reportDuring(type, target, () -> expect(switch (type) {
            case PROFILE -> send("PATCH", "/me/profile", owner, "{\"photoId\":null}");
            case POST -> send("PATCH", "/posts/" + target, owner, "{\"photoIds\":[" + ids[1] + "," + ids[0] + "]}");
            case REVIEW -> send("PATCH", "/me/place-records/" + place, owner, "{\"representativeReview\":{\"photoIds\":[" + ids[1] + "," + ids[0]
                    + "]},\"expectedReview\":{\"id\":\"" + target + "\",\"version\":\"3\"}}");
        }, 200));

        f.assertError(res, 409, "REPORT_CONTENT_CHANGED");
        nothingSaved();
        allCopiesQueued();
    }

    @ParameterizedTest
    @CsvSource({
        "DELETE,404,NOT_FOUND", "PRIVATE,404,NOT_FOUND", "BLOCK,404,NOT_FOUND", "RESTRICT,404,NOT_FOUND",
        "REPORTER_DELETED,409,PROFILE_UNAVAILABLE", "REPORTER_WITHDRAWN,401,SESSION_UNAVAILABLE"
    })
    @DisplayName("복사하는 동안 삭제, 비공개, 차단, 제한되거나 신고자가 바뀌면 정해진 오류이고 사본을 모두 삭제 작업에 등록한다")
    void hiddenWhileCopying(String change, int status, String code) throws Exception {
        UUID post = photoTarget(ReportTargetType.POST, 2);

        HttpResponse<String> res = reportDuring(ReportTargetType.POST, post, () -> {
            switch (change) {
                case "DELETE" -> expect(send("DELETE", "/posts/" + post, owner, null), 204);
                case "PRIVATE" -> expect(send("PATCH", "/me/profile", owner, "{\"visibility\":\"private\"}"), 200);
                case "BLOCK" -> assertThat(send("PUT", "/me/blocks/" + reporter, owner, null).statusCode()).isBetween(200, 204);
                case "RESTRICT" -> f.restrict(owner, null);
                case "REPORTER_DELETED" -> f.deleteProfile(reporter);
                default -> jdbc.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', withdrawal_requested_at = now(), purge_after = now() "
                        + "WHERE id = (SELECT account_id FROM profiles WHERE id = ?)", reporter);
            }
        });

        f.assertError(res, status, code);
        nothingSaved();
        assertThat(copies).hasSize(2);
        allCopiesQueued();
    }

    private interface Change {
        void run() throws Exception;
    }

    /** 첫 사진의 복사를 붙잡아 둔 사이 change를 커밋한다. */
    private HttpResponse<String> reportDuring(ReportTargetType type, UUID target, Change change) throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        SERVER.behave(copying(gate, 0));
        Future<HttpResponse<String>> mine = reportLater(reporter, type, target);
        awaitCopying(1);
        try {
            change.run();
        } finally {
            gate.countDown();
        }
        return await(mine);
    }

    @Test
    @DisplayName("두 사람이 동시에 처음 신고하면 둘 다 201이고, 스냅샷에 담기지 않은 사본만 삭제 작업에 등록한다")
    void queuesLosingCopiesOnly() throws Exception {
        UUID post = photoTarget(ReportTargetType.POST, 2);
        CountDownLatch gate = new CountDownLatch(1);
        SERVER.behave(copying(gate, 0));
        List<Future<HttpResponse<String>>> results = List.of(reportLater(reporter, ReportTargetType.POST, post),
                reportLater(f.member(), ReportTargetType.POST, post));
        awaitCopying(2);

        gate.countDown();

        for (Future<HttpResponse<String>> result : results) {
            expect(await(result), 201);
        }
        assertThat(count("report_snapshots")).isEqualTo(1);
        assertThat(count("reports")).isEqualTo(2);
        List<Job> adopted = savedPhotos();
        assertThat(copies).hasSize(4);
        assertThat(adopted).hasSize(2);
        assertThat(evidenceJobs()).hasSize(2).doesNotContainAnyElementsOf(adopted);
        List<Job> all = new ArrayList<>(adopted);
        all.addAll(evidenceJobs());
        assertThat(all).containsExactlyInAnyOrderElementsOf(copies.stream().map(copy -> queued(copy.key(), copy.generation())).toList());
    }

    // ---- 복사 실패

    @Test
    @DisplayName("세 번째 사진에서 실패하면 503이고, 만든 사본은 버전과 함께, 모르는 사본은 버전 없이 등록하며 로그에 대상과 키를 남기지 않는다")
    void queuesPartialCopies(CapturedOutput output) throws Exception {
        UUID post = photoTarget(ReportTargetType.POST, 5);
        SERVER.behave(copying(null, 3));
        LogCheck logs = LogCheck.fromNow(output);

        f.assertError(report(reporter, ReportTargetType.POST, post, "3"), 503, "SERVICE_UNAVAILABLE");

        nothingSaved();
        assertThat(copies).extracting(Copy::generation).containsExactly("1001", "1002", null);
        allCopiesQueued();
        logs.lacks("대상 ID", post.toString()).lacks("신고자", reporter.toString()).lacks("사본의 키", "reports/").lacks("원본의 키", sources.getFirst());
    }

    @Test
    @DisplayName("저장소가 멈추면 10초 안팎에 503이고, 그동안 다섯째 신고는 바로 503이다")
    void limitsStalledStorage() throws Exception {
        UUID post = photoTarget(ReportTargetType.POST, 2);
        CountDownLatch gate = new CountDownLatch(1);
        SERVER.behave(copying(gate, 0));
        long started = System.nanoTime();
        List<Future<HttpResponse<String>>> stalled = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            stalled.add(reportLater(f.member(), ReportTargetType.POST, post));
        }
        awaitCopying(4);

        long fifthStarted = System.nanoTime();
        f.assertError(report(reporter, ReportTargetType.POST, post, "3"), 503, "SERVICE_UNAVAILABLE");
        assertThat(Duration.ofNanos(System.nanoTime() - fifthStarted)).isLessThan(Duration.ofSeconds(3));
        assertThat(evidenceJobs()).isEmpty();

        for (Future<HttpResponse<String>> result : stalled) {
            f.assertError(await(result), 503, "SERVICE_UNAVAILABLE");
        }
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofSeconds(9), Duration.ofSeconds(14));
        nothingSaved();
        assertThat(evidenceJobs()).hasSize(4).allSatisfy(job -> assertThat(job.version()).isNull());
        gate.countDown();
    }

    // ---- 저장 가능 시간

    @ParameterizedTest
    @CsvSource({"60,201", "61,503"})
    @DisplayName("복사를 시작한 지 1분까지는 접수하고, 지나면 503이고 사본을 삭제 작업에 등록한다")
    void limitsSaveWindow(int seconds, int status) throws Exception {
        UUID post = photoTarget(ReportTargetType.POST, 1);

        expect(reportDuring(ReportTargetType.POST, post, () -> clock.set(NOW.plusSeconds(seconds))), status);

        if (status == 201) {
            assertThat(evidenceJobs()).isEmpty();
        } else {
            nothingSaved();
            allCopiesQueued();
        }
    }

    @Test
    @DisplayName("저장할 때 다른 신고의 스냅샷을 기다리다 1분이 지나도 접수하지 않는다")
    void countsLockWait() throws Exception {
        UUID post = photoTarget(ReportTargetType.POST, 1);

        try (HeldLock held = HeldLock.on("INSERT INTO report_snapshots VALUES (uuidv7(), 'POST', '" + post + "', 3, '{}', now())")) {
            Future<HttpResponse<String>> mine = reportLater(reporter, ReportTargetType.POST, post);
            held.awaitWaiters(1);
            clock.set(NOW.plusSeconds(61));
            held.rollback();
            f.assertError(await(mine), 503, "SERVICE_UNAVAILABLE");
        }

        nothingSaved();
        allCopiesQueued();
    }

    // ---- 저장 실패. 접수됐을 수 있는 사본은 지우지 않는다

    /** 커밋은 됐는데 응답을 받지 못한 경우다. 이때 사본을 등록하면 접수된 신고의 증빙이 지워진다. */
    @Test
    @DisplayName("커밋됐지만 결과를 받지 못하면 접수된 신고의 증빙을 삭제 작업에 등록하지 않는다")
    void keepsCopiesWhenCommitResultIsLost(@Autowired List<ReportTargetReader> readers, @Autowired ReportRepository repository,
            @Autowired EvidencePhotos evidencePhotos, @Autowired MemberPrincipalResolver resolver, @Autowired JsonMapper json,
            @Autowired PlatformTransactionManager transactions, CapturedOutput output) {
        UUID post = photoTarget(ReportTargetType.POST, 2);
        ReportService service = new ReportService(readers, repository, resolver, evidencePhotos, new LosingCommitResult(transactions, 2), json, clock);
        MemberPrincipal member = resolver.resolve(f.bearer(reporter));
        LogCheck logs = LogCheck.fromNow(output);

        assertThatThrownBy(() -> service.submit(member, new ReportSubmission(ReportTargetType.POST, post, "3", ReportReason.SPAM, null)))
                .isInstanceOf(TransactionSystemException.class);

        assertThat(count("reports")).isEqualTo(1);
        assertThat(savedPhotos()).hasSize(2);
        assertThat(count("media_deletion_jobs")).isZero();
        logs.lacks("대상 ID", post.toString()).lacks("사본의 키", "reports/");
    }

    /** nth번째 커밋을 실제로 한 뒤 실패로 알린다. */
    private static final class LosingCommitResult implements PlatformTransactionManager {

        private final PlatformTransactionManager delegate;
        private final int nth;
        private int commits;

        LosingCommitResult(PlatformTransactionManager delegate, int nth) {
            this.delegate = delegate;
            this.nth = nth;
        }

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return delegate.getTransaction(definition);
        }

        @Override
        public void commit(TransactionStatus status) {
            delegate.commit(status);
            if (++commits == nth) {
                throw new TransactionSystemException("커밋 응답을 받지 못했다");
            }
        }

        @Override
        public void rollback(TransactionStatus status) {
            delegate.rollback(status);
        }
    }

    @Test
    @DisplayName("커밋하는 중에 DB 연결이 끊기면 사본을 삭제 작업에 등록하지 않는다")
    void keepsCopiesWhenConnectionDiesAtCommit() throws Exception {
        UUID post = photoTarget(ReportTargetType.POST, 2);
        breakAt("CREATE CONSTRAINT TRIGGER test_break AFTER INSERT ON reports DEFERRABLE INITIALLY DEFERRED FOR EACH ROW",
                "PERFORM pg_terminate_backend(pg_backend_pid());");

        f.assertError(report(reporter, ReportTargetType.POST, post, "3"), 500, "INTERNAL_ERROR");

        assertThat(copies).hasSize(2);
        assertThat(count("media_deletion_jobs")).isZero();
    }

    @Test
    @DisplayName("커밋하기 전에 저장이 실패하면 접수되지 않은 것이 확실하므로 사본을 등록한다")
    void queuesCopiesWhenInsertFails() throws Exception {
        UUID post = photoTarget(ReportTargetType.POST, 2);
        breakAt("CREATE TRIGGER test_break BEFORE INSERT ON reports FOR EACH ROW", "RAISE EXCEPTION 'test';");

        f.assertError(report(reporter, ReportTargetType.POST, post, "3"), 500, "INTERNAL_ERROR");

        nothingSaved();
        allCopiesQueued();
    }

    @Test
    @DisplayName("삭제 작업을 등록하지 못해도 원래 오류를 응답하고, 로그에는 장수와 예외 종류만 남긴다")
    void answersOriginalErrorWhenQueueFails(CapturedOutput output) throws Exception {
        UUID post = photoTarget(ReportTargetType.POST, 1);
        breakAt("CREATE TRIGGER test_break BEFORE INSERT ON media_deletion_jobs FOR EACH ROW", "RAISE EXCEPTION '%', NEW.object_key;");
        LogCheck logs = LogCheck.fromNow(output);

        HttpResponse<String> res = reportDuring(ReportTargetType.POST, post, () -> f.block(owner, reporter));

        f.assertError(res, 404, "NOT_FOUND");
        assertThat(count("media_deletion_jobs")).isZero();
        logs.has("쓰지 않은 증빙 사본의 삭제를 등록하지 못했다: copies=1").lacks("사본의 키", "reports/").lacks("대상 ID", post.toString());
    }

    private void breakAt(String trigger, String body) {
        schemaOwner.execute("CREATE FUNCTION test_break() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN " + body + " RETURN NEW; END $$");
        schemaOwner.execute(trigger + " EXECUTE FUNCTION test_break()");
    }
}
