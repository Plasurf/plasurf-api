package com.plasurf.api.media.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * 연결하려는 이미지 한 장의 현재 상태(잠근 media 행).
 * 근거: plasurf-docs design/data-model.md media(연결 전에 대상 프로필 소유, READY, 미첨부 만료 전인지 확인),
 *       design/api/places-and-records.md "내 장소 기록 변경"(없거나 다른 프로필, 실패한 이미지는 400, 준비 중이거나 삭제 중이면 409
 *       MEDIA_NOT_READY), "이미지 처리 상태 조회"(미첨부 기한이 지난 이미지는 정리 대기 중에도 deleting으로 본다)
 *
 * @param status media.status(PENDING, READY, FAILED, DELETING)
 * @param unattachedExpiresAt 아직 연결된 적 없는 이미지의 정리 기준 시각. 연결된 적이 있으면 null
 */
public record AttachCandidate(UUID id, UUID ownerProfileId, String status, Instant unattachedExpiresAt) {

    /**
     * 요청한 이미지를 모두 연결할 수 있는지 본다. 400 사유가 하나라도 있으면 400, 없고 409 사유가 있으면 409다
     * (문서의 이미지 단계가 "400, 409 MEDIA_NOT_READY" 순서다).
     *
     * @param found 요청한 ID 가운데 찾은 행
     * @throws ApiException 400 VALIDATION_FAILED, 409 MEDIA_NOT_READY
     */
    public static void requireAttachable(Collection<UUID> requested, Map<UUID, AttachCandidate> found, UUID ownerProfileId, Instant now) {
        boolean notReady = false;
        for (UUID id : requested) {
            AttachCandidate media = found.get(id);
            if (media == null || !media.ownerProfileId().equals(ownerProfileId) || media.status().equals("FAILED")) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED);
            }
            notReady |= !media.ready(now);
        }
        if (notReady) {
            throw new ApiException(ErrorCode.MEDIA_NOT_READY);
        }
    }

    /** READY이고, 아직 연결된 적 없는 이미지라면 미첨부 기한 전이다. 상태 조회와 미리보기도 이 판정을 쓴다. */
    boolean ready(Instant now) {
        return status.equals("READY") && (unattachedExpiresAt == null || unattachedExpiresAt.isAfter(now));
    }
}
