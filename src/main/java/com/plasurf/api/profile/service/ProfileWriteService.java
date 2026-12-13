package com.plasurf.api.profile.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberLocks;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.media.service.MediaAttachmentService;
import com.plasurf.api.profile.dto.MyProfileResponse;
import com.plasurf.api.profile.entity.DefaultCandidate;
import com.plasurf.api.profile.entity.NewProfile;
import com.plasurf.api.profile.entity.ProfileDetails;
import com.plasurf.api.profile.entity.ProfilePatch;
import com.plasurf.api.profile.entity.ProfileVisibility;
import com.plasurf.api.profile.entity.Username;
import com.plasurf.api.profile.repository.ProfileWriteRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 내 프로필 수정, 새 프로필 생성, 기본 프로필 지정. 본문의 400은 컨트롤러가 마쳤다.
 * 근거: plasurf-docs design/api/profiles.md "내 프로필 수정", "새 프로필 생성", "기본 프로필 지정", design/data-model.md profiles,
 *       profile_username_reservations, media, policies/product-policy.md "팔로우와 요청 처리"
 *
 * 잠금 순서: 계정 행 → 프로필 행 → 대기 중인 팔로우 요청 행(ID 오름차순) → 이미지 행 → 사용자명 고유 인덱스(data-model media).
 * 팔로우 시작, 요청 결정, 차단은 두 프로필을 ID 순서로 잠근 뒤 요청 행을 바꾸고 계정 행은 잠그지 않는다. 수정은 프로필을 하나만 잠그고,
 * 요청 행은 받는 프로필을 잠근 쪽만 바꾸므로 서로 기다리는 고리가 생기지 않는다. 승인이 만드는 팔로우와 알림은 요청자 프로필에
 * FK 확인(KEY SHARE)만 걸어 요청자의 잠금(NO KEY UPDATE)도 기다리지 않는다.
 * 사용자명을 쓰는 문장을 마지막에 두는 이유: 같은 이름을 쓰려는 다른 트랜잭션은 고유 인덱스에서 이 트랜잭션의 커밋을 기다린다. 그 뒤에 이쪽이
 * 다시 잠금을 기다리면 고리가 될 수 있다.
 */
@Service
@RequiredArgsConstructor
public class ProfileWriteService {

    /** 근거: plasurf-docs design/data-model.md profiles(계정당 활성 프로필은 기본 프로필 포함 최대 5개) */
    static final int MAX_ACTIVE_PROFILES = 5;
    /** 근거: plasurf-docs design/data-model.md profile_username_reservations(이름 반환 시점부터 30일) */
    static final Duration USERNAME_RESERVATION = Duration.ofDays(30);
    /** 근거: plasurf-infra migrations V8 */
    private static final String USERNAME_UNIQUE = "uq_profiles_username";

    private final ProfileWriteRepository profileWriteRepository;
    private final MyProfileService myProfileService;
    private final UsernameAvailabilityService usernameAvailabilityService;
    private final PendingFollowRequests pendingFollowRequests;
    private final MediaAttachmentService mediaAttachmentService;
    private final MemberLocks memberLocks;
    private final MemberPrincipalResolver memberPrincipalResolver;
    private final Clock clock;

    /**
     * 값이 그대로면 아무것도 쓰지 않는다. 사진이 그대로면 이미지를 다시 확인하지 않는다(이미 연결돼 있다).
     * 검사 순서는 문서에 없어 잠금 순서를 따른다: 이미지(400, 409 MEDIA_NOT_READY) → 사용자명(409).
     *
     * @throws ApiException 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE, 400 VALIDATION_FAILED, 409 MEDIA_NOT_READY,
     *         409 USERNAME_UNAVAILABLE
     */
    @Transactional
    public MyProfileResponse update(MemberPrincipal member, ProfilePatch patch) {
        UUID profileId = member.profileId();
        memberLocks.lockAccount(member.accountId());
        Optional<ProfileDetails> locked = profileWriteRepository.lockActive(profileId);
        memberPrincipalResolver.recheck(member);
        ProfileDetails current = locked.orElseThrow(() -> new ApiException(ErrorCode.PROFILE_UNAVAILABLE));
        ProfileDetails next = current.apply(patch);
        if (!next.equals(current)) {
            change(profileId, current, next);
        }
        return myProfileService.find(profileId);
    }

    /**
     * 공개 프로필로 만들고 기본 프로필로 지정하지 않는다. 한도를 먼저 본다: 더 만들 수 없는 계정에 사용자명을 고치라고 답하지 않는다.
     *
     * @throws ApiException 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE, 409 PROFILE_LIMIT_REACHED, 409 USERNAME_UNAVAILABLE
     */
    @Transactional
    public MyProfileResponse create(MemberPrincipal member, NewProfile profile) {
        memberLocks.lockAccount(member.accountId());
        memberPrincipalResolver.recheck(member);
        if (profileWriteRepository.countActive(member.accountId()) >= MAX_ACTIVE_PROFILES) {
            throw new ApiException(ErrorCode.PROFILE_LIMIT_REACHED);
        }
        Instant now = clock.instant();
        // 근거: policies/product-policy.md "프로필 정보"(새 프로필은 공개로 시작)
        UUID created = takingUsername(profile.username(),
                () -> profileWriteRepository.insert(member.accountId(), profile, ProfileVisibility.PUBLIC, now));
        return myProfileService.find(created);
    }

    /**
     * 이미 기본이면 아무것도 쓰지 않는다.
     *
     * @throws ApiException 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE(현재 프로필이나 대상이 삭제됨), 404 NOT_FOUND(없거나 다른 계정 소유)
     */
    @Transactional
    public void changeDefault(MemberPrincipal member, UUID profileId) {
        memberLocks.lockAccount(member.accountId());
        memberPrincipalResolver.recheck(member);
        DefaultCandidate target = profileWriteRepository.lockDefaultCandidate(member.accountId(), profileId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        target.requireActive();
        if (!target.isDefault()) {
            profileWriteRepository.moveDefault(member.accountId(), profileId, clock.instant());
        }
    }

    private void change(UUID profileId, ProfileDetails current, ProfileDetails next) {
        Instant now = clock.instant();
        if (next.openedFrom(current)) {
            pendingFollowRequests.approveAll(profileId, now);
        }
        List<UUID> removed = next.photoDiffersFrom(current) ? current.photos() : List.of();
        if (next.photoDiffersFrom(current)) {
            mediaAttachmentService.lockForRelink(profileId, next.photos(), removed);
        }
        boolean contentChanged = next.contentDiffersFrom(current);
        if (next.renamedFrom(current)) {
            takingUsername(new Username(next.username()), () -> {
                profileWriteRepository.update(profileId, next, contentChanged, now);
                return null;
            });
            // 이름을 돌려준 때부터 센다. 위의 now로 정하면 이미지와 고유 인덱스를 기다린 만큼 짧아진다.
            profileWriteRepository.reserve(current.username(), clock.instant().plus(USERNAME_RESERVATION));
        } else {
            profileWriteRepository.update(profileId, next, contentChanged, now);
        }
        mediaAttachmentService.releaseUnreferenced(removed, now);
    }

    /**
     * 사용자명을 쓰는 문장을 실행하고, 쓴 뒤에 재사용 제한을 다시 확인한다(data-model: 같은 이름의 확인, 사용, 반환을 직렬화한다).
     * 쓴 뒤에 확인하는 이유: 이름을 돌려주는 쪽은 이름 비우기와 예약을 한 트랜잭션에서 커밋하고, 같은 이름을 쓰는 쪽은 고유 인덱스에서
     * 그 커밋을 기다린다. 그래서 쓰기가 성공한 뒤에 읽으면 예약이 반드시 보인다. 먼저 확인만 하면 확인과 쓰기 사이에 다른 프로필이 그 이름을
     * 썼다가 돌려준 경우를 놓친다. 제한 중이면 예외로 쓰기도 되돌아간다.
     * 그래도 쓰기 전에 한 번 더 확인하는 이유: 두 프로필이 서로의 이름으로 동시에 바꾸면 각자 자기 이름을 비운 채 상대의 커밋을 기다려 교착(500)이
     * 된다. 커밋된 이름을 먼저 보면 둘 다 기다리지 않고 409로 끝난다.
     */
    private <T> T takingUsername(Username username, Supplier<T> write) {
        if (!usernameAvailabilityService.isFree(username)) {
            throw new ApiException(ErrorCode.USERNAME_UNAVAILABLE);
        }
        T result;
        try {
            result = write.get();
        } catch (DuplicateKeyException e) {
            String message = NestedExceptionUtils.getMostSpecificCause(e).getMessage();
            if (message != null && message.contains(USERNAME_UNIQUE)) {
                throw new ApiException(ErrorCode.USERNAME_UNAVAILABLE);
            }
            throw e;
        }
        if (usernameAvailabilityService.isReserved(username)) {
            throw new ApiException(ErrorCode.USERNAME_UNAVAILABLE);
        }
        return result;
    }
}
