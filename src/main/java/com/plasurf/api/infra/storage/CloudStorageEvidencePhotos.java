package com.plasurf.api.infra.storage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Cloud Storage의 media 버킷에서 evidence 버킷으로 복사한다. 앱에서 다시 시도하지 않는다. */
@Component
class CloudStorageEvidencePhotos implements EvidencePhotos {

    /** 토큰 발급부터 사진 전체를 복사할 때까지의 상한. 근거: plasurf-docs design/data-lifecycle.md "신고 접수와 증빙 정리" */
    static final Duration MAX_TIME = Duration.ofSeconds(10);

    /**
     * 한 인스턴스에서 동시에 복사하는 신고 수. 넘으면 기다리지 않고 실패한다. 근거: 위 문서의 같은 절.
     * 이유: 요청 스레드가 복사를 기다린다. 제한이 없으면 저장소가 멈췄을 때 신고가 요청 스레드를 모두 차지한다.
     */
    static final int MAX_CONCURRENT = 4;

    private static final Logger log = LoggerFactory.getLogger(CloudStorageEvidencePhotos.class);

    private final CloudStorageObjects storage;
    private final String mediaBucket;
    private final String evidenceBucket;
    private final Duration maxTime;
    private final Semaphore permits = new Semaphore(MAX_CONCURRENT);

    /** 저장소 클라이언트를 빈으로 받지 않고 만든다. 빈으로 두면 회원 API의 다른 코드도 임의의 키로 저장소에 쓸 수 있다. */
    @Autowired
    CloudStorageEvidencePhotos(
            @Value("${plasurf.storage.base-url:}") String baseUrl,
            @Value("${plasurf.storage.media-bucket:}") String mediaBucket,
            @Value("${plasurf.storage.evidence-bucket:}") String evidenceBucket,
            JsonMapper json) {
        this(new CloudStorageObjects(baseUrl, json), mediaBucket, evidenceBucket, MAX_TIME);
    }

    CloudStorageEvidencePhotos(CloudStorageObjects storage, String mediaBucket, String evidenceBucket, Duration maxTime) {
        this.storage = storage;
        this.mediaBucket = mediaBucket.strip();
        this.evidenceBucket = evidenceBucket.strip();
        this.maxTime = maxTime;
        if (this.evidenceBucket.contains("/") || this.evidenceBucket.contains(":")) {
            throw new IllegalStateException("plasurf.storage.evidence-bucket에는 버킷 이름만 넣는다. gs://나 경로는 붙이지 않는다");
        }
        if (!configured()) {
            log.warn("plasurf.storage.media-bucket이나 plasurf.storage.evidence-bucket이 비어 있다. 신고 증빙 사진을 복사하지 못한다.");
        }
    }

    private boolean configured() {
        return !mediaBucket.isEmpty() && !evidenceBucket.isEmpty();
    }

    @Override
    public List<EvidencePhoto> copy(List<String> mediaKeys) throws CopyFailedException {
        if (!configured()) {
            throw new CopyFailedException("BUCKET_NOT_CONFIGURED", true, List.of());
        }
        if (!permits.tryAcquire()) {
            throw new CopyFailedException("TOO_MANY_COPIES", false, List.of());
        }
        try {
            return copyAll(mediaKeys, System.nanoTime() + maxTime.toNanos());
        } finally {
            permits.release();
        }
    }

    /** 사본의 키에는 신고자, 대상, 원본의 ID를 넣지 않는다. 근거: plasurf-docs design/data-model.md "증빙 payload v1" */
    private List<EvidencePhoto> copyAll(List<String> mediaKeys, long deadline) throws CopyFailedException {
        UUID attempt = UUID.randomUUID();
        List<EvidencePhoto> copies = new ArrayList<>();
        for (String mediaKey : mediaKeys) {
            UUID id = UUID.randomUUID();
            String key = "reports/" + attempt + "/" + id + ".webp";
            try {
                String generation = storage.copy(mediaBucket, mediaKey, evidenceBucket, key, "image/webp", "private, no-store", deadline);
                copies.add(new EvidencePhoto(id, key, generation));
            } catch (CloudStorageObjects.StorageException e) {
                // 응답을 받지 못했어도 저장소에서는 복사가 끝났을 수 있다.
                copies.add(new EvidencePhoto(id, key, null));
                throw new CopyFailedException(e.reason(), e.needsAttention(), copies);
            }
        }
        return List.copyOf(copies);
    }
}
