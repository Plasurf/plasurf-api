package com.plasurf.api.mediaprocessor;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** 변환 결과를 반영하는 테이블. 이미지 종류마다 하나이고, 처리 흐름은 같다. */
interface ProcessedImageRepository {

    /**
     * @param ownerProfileId 소유 프로필이 없는 공용 장소 사진이면 null
     * @param displayKey 장소에 연결했거나 정리를 시작한 장소 사진은 null
     */
    record Row(UUID ownerProfileId, String displayKey, String sourceStorageKey, String status) {

        boolean pending() {
            return status.equals("PENDING");
        }
    }

    Optional<Row> find(UUID id);

    /** 전제조건: 트랜잭션 안에서 부른다. */
    Optional<Row> lock(UUID id);

    void markReady(UUID id, long sizeBytes, int width, int height, Instant unattachedExpiresAt, Instant now);

    void markFailed(UUID id, ConversionResult.Failure failure, Instant now);
}
