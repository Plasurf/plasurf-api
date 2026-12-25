package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.ProfileDeletionRequest;
import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.MemberSession;
import com.plasurf.api.auth.entity.VerificationCode;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.media.repository.MediaAttachmentRepository;
import com.plasurf.api.post.repository.PostWriteRepository;
import com.plasurf.api.profile.entity.DefaultCandidate;
import com.plasurf.api.profile.entity.DeletableProfile;
import com.plasurf.api.profile.repository.DeletedTargetRestrictionRepository;
import com.plasurf.api.profile.service.ProfileRemovalService;
import com.plasurf.api.record.repository.PlaceRecordRepository;
import com.plasurf.api.social.service.RelationshipRemovalService;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 프로필 삭제. 코드 확인과 여러 테이블의 정리를 한 트랜잭션으로 묶는다. 각 테이블의 SQL은 그 테이블을 가진 패키지에 있다.
 * auth에 두는 이유: 이메일 코드와 로그인 세션을 확인해야 하고, 다른 기능 패키지는 auth에 의존하지 않아 순환이 생기지 않는다(ArchitectureTest).
 *
 * 근거: plasurf-docs design/api/profiles.md "프로필 삭제", design/data-lifecycle.md "프로필 삭제"
 * 잠금 순서(design/data-model.md media): 계정 → 세션 → 대상과 새 기본 프로필(ID 오름차순) → 코드 → 팔로우 요청(ID 오름차순) →
 *   대상 프로필(FOR UPDATE로 올림) → 소유 이미지(ID 오름차순) → 노출 제한 행. 올리는 이유와 위치는 ProfileRemovalService.holdOffRecords에 있다.
 * 주의: 관리자의 제한 해제는 제한 행 → 프로필 행(FK) 순서라 겹치면 교착될 수 있고, 취소된 쪽은 전부 롤백된다.
 *   회원 계정은 제한 행을 미리 잠글 권한이 없다.
 * 신고, 신고 스냅샷은 남긴다. 노출 제한은 기록을 남기고 지운 프로필, 게시글, 대표 리뷰의 것을 종료한다.
 */
@Service
@RequiredArgsConstructor
public class ProfileDeletionService {

    private final MemberSessionGuard memberSessionGuard;
    private final ProfileRemovalService profileRemovalService;
    private final EmailVerificationRepository emailVerificationRepository;
    private final EmailCodeDigester digester;
    private final RelationshipRemovalService relationshipRemovalService;
    private final PostWriteRepository postWriteRepository;
    private final PlaceRecordRepository placeRecordRepository;
    private final MediaAttachmentRepository mediaAttachmentRepository;
    private final DeletedTargetRestrictionRepository restrictionRepository;
    private final TransactionTemplate transaction;
    private final Clock clock;

    /**
     * 검사 순서는 문서를 따른다: 세션과 계정(401) → 대상(404, 409) → 마지막 활성 프로필(409) → 대체 프로필(400) → 코드(400, 409).
     * 코드를 거절할 때만 값으로 받아 커밋한 뒤 던진다. 틀린 횟수는 남아야 하기 때문이다. 나머지 예외는 모두 롤백된다.
     *   noRollbackFor = ApiException은 버렸다: 정리 도중에 나온 ApiException까지 커밋해 반쯤 지운 상태가 남을 수 있다.
     *
     * @throws ApiException 401 SESSION_UNAVAILABLE, 404 NOT_FOUND, 409 PROFILE_UNAVAILABLE, 409 LAST_PROFILE, 400 VALIDATION_FAILED,
     *         400 EMAIL_CODE_INVALID, 409 EMAIL_CHALLENGE_UNAVAILABLE
     */
    public void delete(MemberPrincipal member, UUID profileId, ProfileDeletionRequest request) {
        Optional<ErrorCode> rejection = transaction.execute(status -> deleteIfConfirmed(member, profileId, request));
        rejection.ifPresent(code -> {
            throw new ApiException(code);
        });
    }

    private Optional<ErrorCode> deleteIfConfirmed(MemberPrincipal member, UUID profileId, ProfileDeletionRequest request) {
        MemberSession session = memberSessionGuard.lock(member).session();
        UUID replacementId = request.replacementDefaultProfileId();
        Map<UUID, DefaultCandidate> locked = profileRemovalService.lock(member.accountId(), profileId, replacementId);
        Optional<EmailVerification> found = emailVerificationRepository
                .lockForProfileDeletion(request.challengeId(), profileId, member.sessionId());

        // 검사에 쓰는 행을 모두 잠근 뒤 검사한다. 잠글 때마다 검사하면 기다리는 동안 만료된 세션보다 다른 거절이 먼저 나가고, 틀린 횟수도 커밋된다.
        Instant submittedAt = clock.instant();
        memberSessionGuard.requireUsable(session, submittedAt);
        DeletableProfile profile = profileRemovalService.requireDeletable(locked, member.accountId(), profileId, replacementId);
        EmailVerification verification = found.orElseThrow(() -> new ApiException(ErrorCode.EMAIL_CHALLENGE_UNAVAILABLE));
        Optional<ErrorCode> rejection = verification.submit(digester.digest(new VerificationCode(request.code())), submittedAt);
        if (rejection.isPresent()) {
            return rejection;
        }

        relationshipRemovalService.lockRequests(profileId);
        profileRemovalService.holdOffRecords(profile);
        relationshipRemovalService.deleteAll(profileId);
        postWriteRepository.deleteAllOf(profileId);
        placeRecordRepository.deleteAllOf(profileId);
        mediaAttachmentRepository.lockReadyOf(profileId);
        // 순서 주의: 제한 종료 함수는 프로필이 DELETED가 된 뒤에만 부를 수 있고, 관리자의 해제를 기다릴 수 있다.
        // 그래서 프로필 삭제와 제한 종료를 마지막 만료 확인 앞에 둔다. 만료됐으면 둘 다 롤백된다.
        profileRemovalService.delete(profile, clock.instant());
        restrictionRepository.endAllOf(profileId);
        // 위에서 다른 요청을 기다리는 동안 세션이나 코드가 만료됐을 수 있어 다시 본다. 만료됐으면 위에서 지운 것도 롤백된다.
        // 기다릴 수 있는 문장은 모두 이 앞에 둔다. 코드와 이미지에 저장할 시각도 이 값이다.
        Instant now = clock.instant();
        memberSessionGuard.requireUsable(session, now);
        if (!verification.isAwaitingVerificationAt(now)) {
            throw new ApiException(ErrorCode.EMAIL_CHALLENGE_UNAVAILABLE);
        }

        verification.markVerified(now);
        verification.consume(now);
        mediaAttachmentRepository.markAllDeletingOf(profileId, now);
        return Optional.empty();
    }
}
