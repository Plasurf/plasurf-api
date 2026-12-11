package com.plasurf.api.media.service;

import com.plasurf.api.media.entity.AttachCandidate;
import com.plasurf.api.media.repository.MediaAttachmentRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 프로필 소유 이미지를 기록에 연결하기 전 확인. 근거: plasurf-docs design/data-model.md media, design/data-lifecycle.md "연결과 파일 삭제" */
@Service
@RequiredArgsConstructor
public class MediaAttachmentService {

    private final MediaAttachmentRepository mediaAttachmentRepository;

    /**
     * 이미지를 잠그고 연결할 수 있는지 확인한 뒤 미첨부 표시를 지운다. 부르는 쪽 트랜잭션에서 연결 행을 넣기 전에 부른다.
     * 잠금은 커밋까지 유지되어, 사이에 미사용 정리가 같은 이미지를 DELETING으로 바꾸지 못한다.
     *
     * @throws com.plasurf.api.common.error.ApiException 400 VALIDATION_FAILED, 409 MEDIA_NOT_READY
     */
    public void attach(UUID ownerProfileId, List<UUID> mediaIds, Instant now) {
        AttachCandidate.requireAttachable(mediaIds, mediaAttachmentRepository.lock(mediaIds), ownerProfileId, now);
        mediaAttachmentRepository.markAttached(mediaIds);
    }
}
