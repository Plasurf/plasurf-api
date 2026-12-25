package com.plasurf.api.post.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberLocks;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.media.service.MediaAttachmentService;
import com.plasurf.api.place.service.PlaceDetailPartsService;
import com.plasurf.api.post.dto.PostCreation;
import com.plasurf.api.post.dto.PostView;
import com.plasurf.api.post.entity.PostCreationKey;
import com.plasurf.api.post.entity.PostDraft;
import com.plasurf.api.post.entity.PostPatch;
import com.plasurf.api.post.repository.PostWriteRepository;
import com.plasurf.api.profile.repository.DeletedTargetRestrictionRepository;
import com.plasurf.api.profile.repository.VisibleProfileSql;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 게시글 작성, 수정, 삭제. 본문과 헤더의 400은 컨트롤러가 마쳤다.
 * 근거: plasurf-docs design/api/feed-and-posts.md "장소 게시글 작성", "게시글 수정", "게시글 삭제", "게시글 응답 형식"(검사 순서),
 *       design/api/README.md "오류와 재시도"(작성 키), design/data-model.md posts, post_creation_keys, media
 *
 * 잠금 순서: 계정 행 → 프로필 행(KEY SHARE) → 작성 키 행(작성) 또는 게시글 행(수정, 삭제) → 이미지 행(ID 오름차순). 계정 파기와 이미지
 * 정리의 순서(계정 → 이미지)에 맞춘 것이다(data-model media).
 * 계정과 프로필은 계정 행을 잠근 뒤 한 번 다시 확인한다. 세 쓰기가 모두 계정 행을 커밋까지 쥐고 있어, 계정 행을 먼저 잠그는 탈퇴와 파기,
 * 이미지를 정리하는 프로필 삭제는 그 뒤에 끼어들지 못한다. 리뷰를 건드리지 않는 내 장소 기록 변경처럼 계정을 잠그지 않는 경로가 없어
 * PlaceRecordWriteService와 달리 두 번 확인하지 않는다.
 * 시각은 잠근 뒤 읽는다. 먼저 읽으면 나중에 커밋한 쓰기가 더 이른 수정 시각을 남긴다(PR #66 2차 리뷰).
 */
@Service
@RequiredArgsConstructor
public class PostWriteService {

    /** 근거: plasurf-docs design/api/README.md "오류와 재시도"(작성 완료 후 24시간) */
    static final Duration KEY_RETENTION = Duration.ofHours(24);

    private final PostWriteRepository postWriteRepository;
    private final PostReadService postReadService;
    private final PlaceDetailPartsService placeDetailPartsService;
    private final MediaAttachmentService mediaAttachmentService;
    private final MemberLocks memberLocks;
    private final MemberPrincipalResolver memberPrincipalResolver;
    private final DeletedTargetRestrictionRepository restrictionRepository;
    private final Clock clock;

    /**
     * 검사 순서: 장소(404) → 같은 키의 결과(200, 409) → 빈 글(400 POST_EMPTY) → 이미지(400, 409 MEDIA_NOT_READY).
     * 키, 게시글, 사진 연결을 함께 커밋한다. 키를 차지한 뒤 실패하면 키도 되돌아가, 같은 키로 고쳐서 다시 보낼 수 있다.
     * 글이 지워졌는지보다 요청이 같은지를 먼저 본다. 다른 요청이면 이 키의 재시도가 아니어서 지워진 글의 결과를 말해 줄 대상이 아니다.
     *
     * @throws ApiException 404 NOT_FOUND, 409 IDEMPOTENCY_KEY_CONFLICT, 409 IDEMPOTENCY_RESULT_GONE, 400 POST_EMPTY, 400 VALIDATION_FAILED,
     *         409 MEDIA_NOT_READY, 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE
     */
    @Transactional
    public PostCreation create(MemberPrincipal member, UUID placeId, String key, PostDraft draft) {
        UUID authorId = member.profileId();
        // 장소 행은 물리적으로 지우지 않아 잠그지 않는다(근거와 주의는 PlaceRecordWriteService.patch).
        placeDetailPartsService.requireExists(placeId);
        lockMember(member);
        Instant now = clock.instant();
        byte[] digest = draft.digest(placeId);
        UUID postId = postWriteRepository.newPostId();
        if (!postWriteRepository.claimKey(authorId, key, digest, postId, now.plus(KEY_RETENTION), now)) {
            PostCreationKey existing = postWriteRepository.findKey(authorId, key);
            existing.requireSameRequest(digest);
            return new PostCreation(postReadService.findIfReadable(authorId, existing.postId())
                    .orElseThrow(() -> new ApiException(ErrorCode.IDEMPOTENCY_RESULT_GONE)), false);
        }
        draft.requireContent();
        mediaAttachmentService.lockForRelink(authorId, draft.photoIds(), List.of());
        postWriteRepository.insert(postId, authorId, placeId, draft, now);
        // 보관은 작성을 마친 때부터 센다. 위의 now로 정하면 이미지 잠금을 기다린 만큼 짧아진다(PR #72 리뷰).
        postWriteRepository.keepKeyUntil(authorId, key, clock.instant().plus(KEY_RETENTION));
        return new PostCreation(postReadService.find(authorId, postId), true);
    }

    /**
     * 검사 순서: 게시글(404, 403) → 수정 결과가 비었는지(400 POST_EMPTY) → 이미지(400, 409 MEDIA_NOT_READY).
     * 내용이 그대로면 버전과 수정 시각을 바꾸지 않는다. 사진이 그대로면 이미지를 다시 확인하지 않는다(이미 연결돼 있다).
     *
     * @throws ApiException 404 NOT_FOUND, 403 FORBIDDEN, 400 POST_EMPTY, 400 VALIDATION_FAILED, 409 MEDIA_NOT_READY,
     *         401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE
     */
    @Transactional
    public PostView update(MemberPrincipal member, UUID postId, PostPatch patch) {
        UUID authorId = member.profileId();
        lockMember(member);
        PostDraft current = lockOwn(postId, authorId);
        Instant now = clock.instant();
        PostDraft next = current.apply(patch);
        next.requireContent();
        if (!next.equals(current)) {
            boolean photosChanged = !next.photoIds().equals(current.photoIds());
            List<UUID> removed = current.photosRemovedBy(next);
            if (photosChanged) {
                mediaAttachmentService.lockForRelink(authorId, next.photoIds(), removed);
            }
            postWriteRepository.update(postId, next, photosChanged, now);
            mediaAttachmentService.releaseUnreferenced(removed, now);
        }
        return postReadService.find(authorId, postId);
    }

    /**
     * 게시글과 사진 연결을 지우고, 어디에도 연결이 남지 않은 이미지를 삭제 대상으로 확정한다. 작성 키는 만료까지 남긴다.
     * 진행 중인 노출 제한은 같은 트랜잭션에서 종료한다.
     *
     * @throws ApiException 404 NOT_FOUND, 403 FORBIDDEN, 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE
     */
    @Transactional
    public void delete(MemberPrincipal member, UUID postId) {
        UUID authorId = member.profileId();
        lockMember(member);
        List<UUID> photos = lockOwn(postId, authorId).photoIds();
        Instant now = clock.instant();
        mediaAttachmentService.lockForRelink(authorId, List.of(), photos);
        postWriteRepository.delete(postId);
        restrictionRepository.end(VisibleProfileSql.Target.POST, postId);
        mediaAttachmentService.releaseUnreferenced(photos, now);
    }

    private void lockMember(MemberPrincipal member) {
        memberLocks.lockAccount(member.accountId());
        memberLocks.holdProfile(member.profileId());
        memberPrincipalResolver.recheck(member);
    }

    /** 자기 글이 아니면, 읽을 수 있는 글은 403, 없거나 읽을 수 없는 글은 404다(볼 수 없는 글이 있다는 것을 드러내지 않는다). */
    private PostDraft lockOwn(UUID postId, UUID authorId) {
        return postWriteRepository.lockOwn(postId, authorId).orElseThrow(() -> new ApiException(
                postReadService.findIfReadable(authorId, postId).isPresent() ? ErrorCode.FORBIDDEN : ErrorCode.NOT_FOUND));
    }
}
