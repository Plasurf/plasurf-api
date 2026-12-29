package com.plasurf.api.mediaprocessor;

import com.plasurf.api.infra.storage.CloudStorageObjects;
import com.plasurf.api.mediaprocessor.ConversionResult.Converted;
import com.plasurf.api.mediaprocessor.ConversionResult.Failure;
import com.plasurf.api.mediaprocessor.ConversionResult.Rejected;
import com.plasurf.api.mediaprocessor.ConversionResult.Retryable;
import com.plasurf.api.mediaprocessor.ProcessedImageRepository.Row;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 업로드 완료 알림 하나를 처리한다. 원본을 받아 바꾸고, 표시용 파일을 저장하고, 결과를 DB에 반영한다.
 * 근거: plasurf-docs design/data-lifecycle.md "업로드와 변환", design/data-model.md "media", "place_photo_uploads",
 *       infrastructure/deployment.md "객체 저장소", "이미지 처리기 실행 한도"
 *
 * 받기, 변환, 저장하는 동안에는 DB 연결과 트랜잭션을 잡지 않는다. 반영할 때 행을 잠그고 상태와 시한을 다시 확인한다.
 * 로그에는 이미지 종류와 ID, 결과, 실패 코드, 걸린 시간, 예외 종류만 남긴다.
 */
@Service
class ImageProcessingService {

    /** DONE은 다시 받을 필요가 없고, RETRY는 다시 받아야 한다. */
    enum Response {
        DONE,
        RETRY
    }

    /** 처리 1회의 상한. 설정으로 줄일 수만 있다. 근거: plasurf-docs design/data-lifecycle.md "업로드와 변환" */
    static final Duration MAX_TIME = ImageConverter.MAX_TIME;

    /** 업로드 완료부터의 전체 처리 시한. 근거: 위 문서의 같은 절 */
    static final Duration TOTAL_DEADLINE = Duration.ofMinutes(5);

    /** 변환한 미첨부 파일의 보관 시간. 근거: 위 문서의 같은 절 */
    static final Duration UNATTACHED_RETENTION = Duration.ofHours(24);

    /**
     * DB 트랜잭션 하나의 상한. 앱 내부 값이다. 처리 60초 뒤의 반영은 많아야 트랜잭션 둘이고, 각각 연결 대기 2초
     * (application-mediaprocessor.yml)를 더해 합이 10초다. Cloud Run의 75초 안에 응답하려는 것이다.
     */
    private static final int TRANSACTION_SECONDS = 3;

    private static final String SOURCE_GENERATION = "sourceGeneration";

    private static final Logger log = LoggerFactory.getLogger(ImageProcessingService.class);

    /** 이번 시도가 정한 결과. failure가 null이면 READY로 바꾼다. */
    private record Outcome(Failure failure, long sizeBytes, int width, int height, boolean createdFile) {

        static Outcome failed(Failure failure, boolean createdFile) {
            return new Outcome(failure, 0, 0, 0, createdFile);
        }
    }

    /** 반영 트랜잭션의 결과. skipped는 그 사이 끝나 있어 바꾸지 않은 행의 상태이고, failed는 FAILED로 바꾼 코드다. */
    private record Settled(String result, String skipped, Failure failed) {
    }

    private final ProcessedMediaRepository media;
    private final ProcessedPlacePhotoRepository placePhotos;
    private final ProcessorDeletionJobs deletions;
    private final CloudStorageObjects storage;
    private final ImageConverter converter;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final String uploadsBucket;
    private final String mediaBucket;
    private final Duration timeLimit;
    private final ConversionFailureMetrics metrics;
    /** 원본을 받기 전부터 1건으로 막는다. 원본과 결과가 메모리에 있다. */
    private final Semaphore permit = new Semaphore(1);

    ImageProcessingService(ProcessedMediaRepository media, ProcessedPlacePhotoRepository placePhotos,
            ProcessorDeletionJobs deletions, CloudStorageObjects storage, ImageConverter converter,
            PlatformTransactionManager transactionManager, Clock clock,
            @Value("${plasurf.storage.uploads-bucket:}") String uploadsBucket,
            @Value("${plasurf.storage.media-bucket:}") String mediaBucket,
            @Value("${plasurf.media-processor.time-limit:60s}") Duration timeLimit,
            ConversionFailureMetrics metrics) {
        if (timeLimit.toMillis() <= 0 || timeLimit.compareTo(MAX_TIME) > 0) {
            throw new IllegalStateException("plasurf.media-processor.time-limit은 1ms 이상 60s 이하여야 한다");
        }
        this.media = media;
        this.placePhotos = placePhotos;
        this.deletions = deletions;
        this.storage = storage;
        this.converter = converter;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setTimeout(TRANSACTION_SECONDS);
        this.clock = clock;
        this.uploadsBucket = requireBucket("plasurf.storage.uploads-bucket", uploadsBucket);
        this.mediaBucket = requireBucket("plasurf.storage.media-bucket", mediaBucket);
        this.timeLimit = timeLimit;
        this.metrics = metrics;
    }

    String uploadsBucket() {
        return uploadsBucket;
    }

    /** @param receivedAt 요청을 받은 때의 System.nanoTime(). 처리 시한은 여기부터다 */
    Response process(StorageEvent event, long receivedAt) {
        UUID id = event.imageId();
        long deadline = receivedAt + timeLimit.toNanos();
        ProcessedImageRepository repository = switch (event.kind()) {
            case MEMBER -> media;
            case PLACE -> placePhotos;
        };
        try {
            Optional<Row> found = inTransaction(() -> repository.find(id));
            if (found.isEmpty() || !found.get().pending()) {
                return done(event, "IGNORED_NOT_PENDING", receivedAt);
            }
            Row row = found.get();
            if (expired(event)) {
                return settle(repository, event, row, Outcome.failed(Failure.PROCESSING_FAILED, false), receivedAt);
            }
            if (!permit.tryAcquire()) {
                return retry(event, "BUSY", receivedAt);
            }
            try {
                return convertAndStore(repository, event, row, deadline, receivedAt);
            } finally {
                permit.release();
            }
        } catch (CloudStorageObjects.StorageException e) {
            if (e.needsAttention()) {
                log.error("저장소 요청이 실패했다: kind={} imageId={} reason={}", event.kind(), id, e.reason());
            }
            return retry(event, "STORAGE_" + e.reason(), receivedAt);
        } catch (RuntimeException e) {
            // 메시지에는 SQL이나 값이 들어 있을 수 있어 종류만 남긴다. 공통 오류 처리기에 맡기면 500이 된다.
            log.error("이미지를 처리하지 못했다: kind={} imageId={} exception={}", event.kind(), id, e.getClass().getName());
            return retry(event, "ERROR", receivedAt);
        }
    }

    private Response convertAndStore(ProcessedImageRepository repository, StorageEvent event, Row row, long deadline, long receivedAt) {
        // 상한보다 한 바이트 더 읽어 넘는지를 변환기가 본다.
        Optional<byte[]> source = storage.download(uploadsBucket, event.objectName(), event.generation(),
                ImageConverter.MAX_SOURCE_BYTES + 1, deadline);
        if (source.isEmpty()) {
            // 같은 키에 다시 올려 그 버전이 없어졌다. 새 버전의 알림이 처리한다.
            return done(event, "IGNORED_GENERATION_GONE", receivedAt);
        }
        return switch (converter.convert(source.get(), Duration.ofNanos(deadline - System.nanoTime()))) {
            case Retryable retryable -> retry(event, "CONVERSION_" + retryable.cause(), receivedAt);
            case Rejected rejected -> settle(repository, event, row, Outcome.failed(rejected.failure(), false), receivedAt);
            case Converted converted -> settle(repository, event, row, store(event, row, converted, deadline), receivedAt);
        };
    }

    /**
     * 없을 때만 만든다. 이미 있으면 같은 원본 버전에서 만든 것만 쓰고, 다르면 덮어쓰지 않고 실패로 끝낸다.
     * 근거: plasurf-docs design/data-lifecycle.md "업로드와 변환"
     */
    private Outcome store(StorageEvent event, Row row, Converted converted, long deadline) {
        boolean created = storage.create(mediaBucket, row.displayKey(), converted.content(), "image/webp", event.kind().cacheControl,
                Map.of(SOURCE_GENERATION, event.generation()), deadline);
        if (created) {
            return new Outcome(null, converted.content().length, converted.width(), converted.height(), true);
        }
        CloudStorageObjects.ObjectInfo existing = storage.stat(mediaBucket, row.displayKey(), deadline)
                .orElseThrow(() -> new IllegalStateException("있다고 답한 객체가 없다"));
        if (!event.generation().equals(existing.metadata().get(SOURCE_GENERATION))) {
            return Outcome.failed(Failure.PROCESSING_FAILED, false);
        }
        // 같은 원본의 결과라 가로와 세로는 이번에 바꾼 값과 같다. 바이트 수는 저장된 객체의 것이다.
        return new Outcome(null, existing.size(), converted.width(), converted.height(), false);
    }

    /**
     * 행을 잠그고 PENDING과 5분을 다시 확인한 뒤 상태 전환과 삭제 작업 등록을 함께 커밋한다.
     */
    private Response settle(ProcessedImageRepository repository, StorageEvent event, Row first, Outcome outcome, long receivedAt) {
        UUID id = event.imageId();
        Settled settled = inTransaction(() -> {
            Optional<Row> locked = repository.lock(id);
            if (locked.isEmpty() || !locked.get().pending()) {
                String status = locked.map(Row::status).orElse("REMOVED");
                return new Settled("SKIPPED_" + status, status, null);
            }
            Row row = locked.get();
            Instant now = clock.instant();
            // 시한이 지난 결과는 연결하지 않는다.
            Failure failure = expired(event) ? Failure.PROCESSING_FAILED : outcome.failure();
            if (failure == null) {
                repository.markReady(id, outcome.sizeBytes(), outcome.width(), outcome.height(), now.plus(UNATTACHED_RETENTION), now);
                deletions.queueSource(row.ownerProfileId(), row.sourceStorageKey(), now);
                return new Settled("READY", null, null);
            }
            // 표시용 키도 늘 등록한다. 앞선 시도가 저장한 뒤 반영에 실패했을 수 있고, media 버킷에는 자동 삭제가 없다.
            repository.markFailed(id, failure, now);
            deletions.queueSource(row.ownerProfileId(), row.sourceStorageKey(), now);
            // 장소 사진은 잠근 행의 표시용 키가 비어 있을 수 있어 처음 읽은 키를 쓴다. 회원 이미지의 키는 바뀌지 않는다.
            deletions.queueDisplay(row.ownerProfileId(), first.displayKey(), now);
            return new Settled("FAILED_" + failure, null, failure);
        });
        // 커밋된 뒤에 센다. 롤백되면 위에서 예외로 끝난다.
        if (settled.failed() != null) {
            metrics.failed(settled.failed());
        }
        if (settled.skipped() != null) {
            queueOrphan(first, settled.skipped(), outcome);
        }
        return done(event, settled.result(), receivedAt);
    }

    /**
     * 그 사이 다른 쪽이 이 이미지를 끝냈을 때 남는 파일. READY면 다른 시도가 이번에 만든 파일을 재사용했을 수 있어 등록하지 않는다.
     * ATTACHED는 READY를 거쳐 장소에 연결된 장소 사진이라 그 파일을 지우면 안 된다.
     * 잠금을 푼 뒤 따로 등록한다. 삭제 작업의 FK가 프로필 행을 잠그므로, 프로필 행 다음에 미디어 행을 잠그는 프로필 삭제와
     * 서로 기다리지 않게 한다.
     */
    private void queueOrphan(Row first, String status, Outcome outcome) {
        if (outcome.createdFile() && !status.equals("READY") && !status.equals("ATTACHED")) {
            inTransaction(() -> {
                deletions.queueDisplay(first.ownerProfileId(), first.displayKey(), clock.instant());
                return null;
            });
        }
    }

    private boolean expired(StorageEvent event) {
        return clock.instant().isAfter(event.uploadedAt().plus(TOTAL_DEADLINE));
    }

    private <T> T inTransaction(Supplier<T> work) {
        return transaction.execute(status -> work.get());
    }

    private static Response done(StorageEvent event, String result, long receivedAt) {
        log.info("이미지 처리: kind={} imageId={} result={} elapsedMs={}", event.kind(), event.imageId(), result,
                elapsedMillis(receivedAt));
        return Response.DONE;
    }

    private static Response retry(StorageEvent event, String reason, long receivedAt) {
        log.warn("이미지 처리를 다시 받는다: kind={} imageId={} result={} elapsedMs={}", event.kind(), event.imageId(), reason,
                elapsedMillis(receivedAt));
        return Response.RETRY;
    }

    private static long elapsedMillis(long since) {
        return Duration.ofNanos(System.nanoTime() - since).toMillis();
    }

    private static String requireBucket(String name, String value) {
        String bucket = value.strip();
        if (bucket.isEmpty() || bucket.contains("/") || bucket.contains(":")) {
            throw new IllegalStateException(name + "에 버킷 이름만 넣는다. 비워 둘 수 없고 gs://나 경로는 붙이지 않는다");
        }
        return bucket;
    }
}
