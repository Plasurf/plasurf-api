package com.plasurf.api.profile.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.profile.entity.DefaultCandidate;
import com.plasurf.api.profile.entity.DeletableProfile;
import com.plasurf.api.profile.entity.ProfileStatus;
import com.plasurf.api.profile.repository.ProfileWriteRepository;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 프로필 삭제에서 프로필 행이 맡는 부분. 삭제 전체는 auth의 ProfileDeletionService가 묶고, 계정 행을 잠근 뒤
 * lock → requireDeletable → holdOffRecords → delete 순서로 부른다. 근거: plasurf-docs design/api/profiles.md "프로필 삭제", design/data-lifecycle.md "프로필 삭제", design/data-model.md profiles
 */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class ProfileRemovalService {

    private final ProfileWriteRepository profileWriteRepository;

    /**
     * 대상과 새 기본 프로필을 잠그기만 한다. 검사를 나눈 이유: 부르는 쪽이 잠금을 모두 얻은 뒤 세션부터 다시 확인해야 해서다.
     *
     * @param replacementId 요청이 보낸 새 기본 프로필. 없으면 null
     * @return 잠근 이 계정의 프로필. requireDeletable에 넘긴다
     */
    public Map<UUID, DefaultCandidate> lock(UUID accountId, UUID profileId, UUID replacementId) {
        return profileWriteRepository.lockForDeletion(accountId, profileId, replacementId);
    }

    /**
     * 잠근 프로필을 지울 수 있는지 확인한다. 검사 순서는 문서를 따른다: 대상 → 마지막 활성 프로필 → 대체 프로필.
     *
     * @param locked lock이 돌려준 값
     * @param replacementId lock에 넘긴 값. 기본이 아닌 프로필을 지울 때는 쓰지 않는다
     * @throws ApiException 404 NOT_FOUND(없거나 다른 계정 소유), 409 PROFILE_UNAVAILABLE(삭제됨), 409 LAST_PROFILE, 400 VALIDATION_FAILED(대체 프로필)
     */
    public DeletableProfile requireDeletable(Map<UUID, DefaultCandidate> locked, UUID accountId, UUID profileId, UUID replacementId) {
        DefaultCandidate target = locked.get(profileId);
        if (target == null) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
        target.requireActive();
        if (profileWriteRepository.countActive(accountId) == 1) {
            throw new ApiException(ErrorCode.LAST_PROFILE);
        }
        UUID newDefaultId = null;
        if (target.isDefault()) {
            DefaultCandidate replacement = locked.get(replacementId);
            if (replacement == null || replacementId.equals(profileId) || replacement.status() != ProfileStatus.ACTIVE) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED);
            }
            newDefaultId = replacementId;
        }
        return new DeletableProfile(accountId, profileId, profileWriteRepository.findUsername(profileId), newDefaultId);
    }

    /**
     * 이 프로필로 쓰고 있는 장소 기록이 커밋될 때까지 기다리고, 새 기록은 삭제가 커밋될 때까지 기다리게 한다.
     * 이유: 리뷰를 바꾸지 않는 장소 기록 변경은 계정 행을 잠그지 않고 프로필 행에 KEY SHARE만 건다(PlaceRecordWriteService). lock의 잠금은
     *   그것과 부딪히지 않아, 커밋 전인 기록을 보지 못하고 지나가면 지운 프로필에 기록이 남는다.
     * 주의: 관련 팔로우 요청을 모두 잠근 뒤에 부른다. 상대가 공개로 바꾸며 요청을 자동 승인하면 요청 행을 잠근 채 이 행에 KEY SHARE를 걸어서,
     *   먼저 이 잠금을 쥐고 요청 행을 기다리면 교착된다.
     */
    public void holdOffRecords(DeletableProfile profile) {
        profileWriteRepository.lockAgainstReferences(profile.id());
    }

    /** 사진 참조도 비우므로 소유 이미지를 정리하기 전에 부른다. 행과 content_version은 감사 연결용으로 남는다(문서). */
    public void delete(DeletableProfile profile, Instant now) {
        if (profile.newDefaultId() != null) {
            profileWriteRepository.moveDefault(profile.accountId(), profile.newDefaultId(), now);
        }
        profileWriteRepository.markDeleted(profile.id(), now);
        profileWriteRepository.reserve(profile.username(), now.plus(ProfileWriteService.USERNAME_RESERVATION));
    }
}
