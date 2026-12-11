package com.plasurf.api.media.service;

import com.plasurf.api.media.entity.AttachCandidate;
import com.plasurf.api.media.repository.MediaAttachmentRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 프로필 소유 이미지를 기록에 연결하고 떼어 내는 처리. 부르는 쪽 트랜잭션 안에서 아래 순서로 부른다.
 * 1. lockForRelink: 붙일 이미지와 뗄 이미지를 함께 ID 순서로 잠그고, 붙일 이미지를 확인한다.
 * 2. 부르는 쪽이 연결 행을 바꾼다.
 * 3. releaseUnreferenced: 뗀 이미지 가운데 어디에도 연결이 남지 않은 것을 삭제 대상으로 확정한다.
 * 잠금은 커밋까지 유지되어, 사이에 미사용 정리나 다른 연결 변경이 같은 이미지의 상태와 참조를 바꾸지 못한다.
 * 두 메서드는 부르는 쪽 트랜잭션이 없으면 예외를 낸다(MANDATORY). 트랜잭션 밖에서 부르면 잠금이 문장마다 풀려 확인과 연결이 갈라진다.
 *
 * 근거: plasurf-docs design/data-model.md media, media_deletion_jobs, design/data-lifecycle.md "연결과 파일 삭제"
 */
@Service
@RequiredArgsConstructor
public class MediaAttachmentService {

    private final MediaAttachmentRepository mediaAttachmentRepository;
    private final Clock clock;

    /**
     * @param attach 연결 뒤 남을 이미지 전부(이미 연결돼 있던 것 포함)
     * @param detach 연결이 끊기는 이미지
     * @throws com.plasurf.api.common.error.ApiException 400 VALIDATION_FAILED, 409 MEDIA_NOT_READY
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockForRelink(UUID ownerProfileId, List<UUID> attach, List<UUID> detach) {
        Set<UUID> all = new LinkedHashSet<>(attach);
        all.addAll(detach);
        Map<UUID, AttachCandidate> locked = mediaAttachmentRepository.lock(all);
        // 미첨부 기한은 잠근 뒤 읽은 시각으로 판정한다. 요청 처음 시각을 쓰면 잠금을 기다리는 사이 기한이 지난 이미지를 연결할 수 있다(PR #66 리뷰).
        AttachCandidate.requireAttachable(attach, locked, ownerProfileId, clock.instant());
        mediaAttachmentRepository.markAttached(attach);
    }

    /** 전제조건: lockForRelink로 잠갔고 연결 행 변경을 반영했다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseUnreferenced(List<UUID> detached, Instant now) {
        for (UUID mediaId : detached) {
            if (!mediaAttachmentRepository.referenced(mediaId)) {
                mediaAttachmentRepository.markDeleting(mediaId, now);
            }
        }
    }
}
