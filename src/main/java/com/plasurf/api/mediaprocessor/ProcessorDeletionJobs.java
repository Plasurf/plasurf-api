package com.plasurf.api.mediaprocessor;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 처리기가 등록하는 파일 삭제 작업. 이미지 종류가 함께 쓴다.
 * 근거: plasurf-docs design/data-model.md "media_deletion_jobs"
 */
@Repository
@RequiredArgsConstructor
class ProcessorDeletionJobs {

    /** 회원 파일은 소유 프로필을 기록하고 공용 장소 사진은 비운다. object_version은 다른 삭제 작업처럼 비운다. */
    private static final String QUEUE = "INSERT INTO media_deletion_jobs (id, owner_profile_id, bucket_code, object_key, status, "
            + "attempt_count, created_at, updated_at) VALUES (uuidv7(), ?, ?, ?, 'QUEUED', 0, ?, ?)";

    private final JdbcTemplate jdbc;

    // 버킷마다 메서드를 둔다. 부르는 쪽이 코드를 문자열로 넘기면 원본과 표시용이 뒤바뀔 수 있고, 틀린 버킷의 파일은 지워지지 않고 남는다.

    void queueSource(UUID ownerProfileId, String objectKey, Instant now) {
        queue(ownerProfileId, "uploads", objectKey, now);
    }

    void queueDisplay(UUID ownerProfileId, String objectKey, Instant now) {
        queue(ownerProfileId, "media", objectKey, now);
    }

    /** 키가 비어 있으면 지울 파일을 알 수 없어 등록하지 않는다. object_key는 NOT NULL이라 넣으면 반영 전체가 되돌아간다. */
    private void queue(UUID ownerProfileId, String bucketCode, String objectKey, Instant now) {
        if (objectKey != null) {
            jdbc.update(QUEUE, ownerProfileId, bucketCode, objectKey, now.atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC));
        }
    }
}
