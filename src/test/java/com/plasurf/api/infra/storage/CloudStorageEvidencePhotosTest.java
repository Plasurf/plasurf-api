package com.plasurf.api.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.plasurf.api.infra.storage.EvidencePhotos.CopyFailedException;
import com.plasurf.api.support.FakeStorageServer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

/** 근거: plasurf-docs design/data-lifecycle.md "신고 접수와 증빙 정리", design/data-model.md "증빙 payload v1" */
@DisplayName("신고 증빙 사진 복사")
class CloudStorageEvidencePhotosTest {

    private static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final Duration LONG = Duration.ofSeconds(10);

    private final JsonMapper json = JsonMapper.builder().build();
    private final FakeStorageServer server = new FakeStorageServer();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void stop() {
        executor.shutdownNow();
        server.close();
    }

    private CloudStorageEvidencePhotos photos(Duration maxTime) {
        return new CloudStorageEvidencePhotos(new CloudStorageObjects(server.baseUrl(), json), "media", "evidence", maxTime);
    }

    /** n번째 요청에 generation 100+n을 준다. */
    private FakeStorageServer.Behavior copying() {
        return exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            FakeStorageServer.respond(200, ("{\"done\":true,\"resource\":{\"generation\":\"" + (100 + paths.size()) + "\"}}")
                    .getBytes(StandardCharsets.UTF_8)).handle(exchange);
        };
    }

    private static CopyFailedException failure(CloudStorageEvidencePhotos photos, String... keys) {
        return catchThrowableOfType(CopyFailedException.class, () -> photos.copy(List.of(keys)));
    }

    @Test
    @DisplayName("media에서 evidence로 순서대로 복사하고, 한 시도의 사본은 같은 경로 아래 서로 다른 UUID로 둔다")
    void copiesInOrder() throws Exception {
        server.behave(copying());
        CloudStorageEvidencePhotos photos = photos(LONG);

        List<EvidencePhoto> copies = photos.copy(List.of("members/a.webp", "members/b.webp"));
        List<EvidencePhoto> next = photos.copy(List.of("members/a.webp"));

        assertThat(copies).extracting(EvidencePhoto::objectVersion).containsExactly("101", "102");
        assertThat(copies).allSatisfy(copy -> assertThat(copy.objectKey()).matches("reports/" + UUID_PATTERN + "/" + copy.id() + "\\.webp"));
        assertThat(paths).containsExactly(
                "/storage/v1/b/media/o/members/a.webp/rewriteTo/b/evidence/o/" + copies.get(0).objectKey(),
                "/storage/v1/b/media/o/members/b.webp/rewriteTo/b/evidence/o/" + copies.get(1).objectKey(),
                "/storage/v1/b/media/o/members/a.webp/rewriteTo/b/evidence/o/" + next.getFirst().objectKey());
        assertThat(copies.get(0).id()).isNotEqualTo(copies.get(1).id());
        assertThat(attempt(copies.get(0))).isEqualTo(attempt(copies.get(1))).isNotEqualTo(attempt(next.getFirst()));
    }

    private static String attempt(EvidencePhoto copy) {
        return copy.objectKey().split("/")[1];
    }

    @Test
    @DisplayName("중간에 실패하면 멈추고, 만든 사본은 버전과 함께, 모르는 사본은 버전 없이 알린다")
    void reportsLeftovers() {
        FakeStorageServer.Behavior copying = copying();
        server.behave(exchange -> {
            if (paths.size() < 2) {
                copying.handle(exchange);
                return;
            }
            paths.add(exchange.getRequestURI().getPath());
            FakeStorageServer.respond(503, new byte[0]).handle(exchange);
        });

        CopyFailedException thrown = failure(photos(LONG), "members/a", "members/b", "members/c", "members/d");

        assertThat(thrown.reason()).isEqualTo("HTTP_503");
        assertThat(thrown.needsAttention()).isFalse();
        assertThat(thrown.leftovers()).extracting(EvidencePhoto::objectVersion).containsExactly("101", "102", null);
        assertThat(paths).hasSize(3);
        assertThat(paths.getLast()).endsWith("/rewriteTo/b/evidence/o/" + thrown.leftovers().getLast().objectKey());
    }

    /** 한 장마다 시한을 새로 주면 끝나지 않고 세 장을 모두 복사한다. */
    @Test
    @DisplayName("시한은 사진마다가 아니라 전체를 합쳐 잰다")
    void limitsWholeAttempt() {
        FakeStorageServer.Behavior copying = copying();
        server.behave(exchange -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            copying.handle(exchange);
        });

        CopyFailedException thrown = failure(photos(Duration.ofSeconds(1)), "members/a", "members/b", "members/c");

        assertThat(thrown.reason()).isEqualTo("TIMEOUT");
        assertThat(thrown.leftovers()).hasSizeBetween(1, 2);
        assertThat(thrown.leftovers().getLast().objectVersion()).isNull();
    }

    @Test
    @DisplayName("동시에 4건까지 복사하고 다섯째는 기다리지 않고 실패하며, 끝나면 다시 받는다")
    void limitsConcurrentCopies() throws Exception {
        CountDownLatch arrived = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        FakeStorageServer.Behavior copying = copying();
        server.behave(exchange -> {
            arrived.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            copying.handle(exchange);
        });
        CloudStorageEvidencePhotos photos = photos(LONG);
        List<Future<List<EvidencePhoto>>> running = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            running.add(executor.submit(() -> photos.copy(List.of("members/a"))));
        }
        assertThat(arrived.await(5, TimeUnit.SECONDS)).isTrue();

        CopyFailedException fifth = failure(photos, "members/a");

        assertThat(fifth.reason()).isEqualTo("TOO_MANY_COPIES");
        assertThat(fifth.leftovers()).isEmpty();
        release.countDown();
        for (Future<List<EvidencePhoto>> result : running) {
            assertThat(result.get(10, TimeUnit.SECONDS)).hasSize(1);
        }
        server.behave(FakeStorageServer.respond(503, new byte[0]));
        for (int i = 0; i < 5; i++) {
            assertThat(failure(photos, "members/a").reason()).isEqualTo("HTTP_503");
        }
    }

    @Test
    @DisplayName("버킷이 하나라도 없으면 앱은 뜨고 복사만 실패하며, 이름이 아닌 값이면 뜨지 않는다")
    void handlesMissingBuckets() {
        for (Map.Entry<String, String> buckets : List.of(Map.entry("", "evidence"), Map.entry("media", " "), Map.entry("", ""))) {
            CopyFailedException thrown = failure(new CloudStorageEvidencePhotos(new CloudStorageObjects(server.baseUrl(), json),
                    buckets.getKey(), buckets.getValue(), LONG), "members/a");
            assertThat(thrown.reason()).isEqualTo("BUCKET_NOT_CONFIGURED");
            assertThat(thrown.leftovers()).isEmpty();
        }
        assertThat(paths).isEmpty();
        for (String name : List.of("gs://evidence", "evidence/reports")) {
            assertThatThrownBy(() -> new CloudStorageEvidencePhotos("", "media", name, json)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("plasurf.storage.evidence-bucket");
        }
    }

    @Test
    @DisplayName("버킷 이름을 설정에서 읽는다")
    void readsSettings() {
        server.behave(copying());
        new ApplicationContextRunner().withBean(JsonMapper.class, () -> json).withUserConfiguration(CloudStorageEvidencePhotos.class)
                .withPropertyValues("plasurf.storage.base-url=" + server.baseUrl(), "plasurf.storage.media-bucket=m",
                        "plasurf.storage.evidence-bucket=e")
                .run(context -> {
                    assertThatCode(() -> context.getBean(EvidencePhotos.class).copy(List.of("members/a"))).doesNotThrowAnyException();
                    assertThat(paths.getFirst()).startsWith("/storage/v1/b/m/o/members/a/rewriteTo/b/e/o/reports/");
                });
    }
}
