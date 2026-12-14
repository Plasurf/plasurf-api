package com.plasurf.api.social.service;

import com.plasurf.api.social.repository.BlockRepository;
import com.plasurf.api.social.repository.FollowRepository;
import com.plasurf.api.social.repository.FollowRequestRepository;
import com.plasurf.api.social.repository.NotificationRepository;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 지우는 프로필의 관계와 알림 정리. 삭제 전체를 묶는 쪽(auth의 ProfileDeletionService)이 프로필 행을 잠근 뒤 lockRequests → deleteAll 순서로 부른다.
 * 프로필 행을 잠그면 팔로우, 요청, 차단(lockPair)이 커밋까지 기다리므로 지운 뒤에 새 관계가 생기지 않는다.
 * 근거: plasurf-docs design/data-lifecycle.md "프로필 삭제", design/data-model.md media(잠금 순서)
 */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class RelationshipRemovalService {

    private final FollowRequestRepository followRequestRepository;
    private final NotificationRepository notificationRepository;
    private final FollowRepository followRepository;
    private final BlockRepository blockRepository;

    /**
     * 상대가 공개로 바꾸며 자동 승인하는 중이면 그 커밋을 기다린다. 자동 승인은 이 프로필 행을 잠그지 않고 요청 행만 잠근 채 팔로우와 알림을
     * 만들어서, 여기서 기다리지 않으면 그 행들을 보지 못하고 지나간다.
     */
    public void lockRequests(UUID profileId) {
        followRequestRepository.lockAllOf(profileId);
    }

    /** 알림이 요청을 참조해 알림부터 지운다. */
    public void deleteAll(UUID profileId) {
        notificationRepository.deleteAllOf(profileId);
        followRequestRepository.deleteAllOf(profileId);
        followRepository.deleteAllOf(profileId);
        blockRepository.deleteAllOf(profileId);
    }
}
