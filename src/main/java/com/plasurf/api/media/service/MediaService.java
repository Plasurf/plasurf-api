package com.plasurf.api.media.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberLocks;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.infra.storage.MemberImageUrls;
import com.plasurf.api.infra.storage.MemberImageUrls.SignedUpload;
import com.plasurf.api.media.dto.MediaStatusView;
import com.plasurf.api.media.dto.MediaUploadRequest;
import com.plasurf.api.media.dto.MediaUploadView;
import com.plasurf.api.media.entity.MemberImage;
import com.plasurf.api.media.entity.UploadLimit;
import com.plasurf.api.media.repository.MediaRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 회원 이미지의 업로드 발급, 처리 상태, 미리보기. 근거: plasurf-docs design/api/places-and-records.md "이미지 업로드와 열람"
 */
@Service
@RequiredArgsConstructor
public class MediaService {

    private final MediaRepository mediaRepository;
    private final MemberImageUrls memberImageUrls;
    private final MemberLocks memberLocks;
    private final MemberPrincipalResolver memberPrincipalResolver;
    private final Clock clock;

    /**
     * 잠금 순서는 다른 회원 쓰기와 같다(MemberLocks). 객체 키에는 이미지 ID만 써서 프로필 ID나 파일 이름이 드러나지 않고,
     * 처리기가 객체 이름에서 ID를 바로 얻는다. 서명은 서버 안의 계산이라 트랜잭션 안에서 해도 외부 호출이 없다.
     *
     * 한도는 계정 잠금을 얻은 뒤에 센다. 같은 계정의 발급이 차례로 처리돼 동시에 요청해도 넘지 않는다.
     *
     * @throws ApiException 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE, 429 MEDIA_UPLOAD_RATE_LIMITED, 503 SERVICE_UNAVAILABLE(서명 설정 없음. 행을 만들지 않는다)
     */
    @Transactional
    public MediaUploadView issue(MemberPrincipal member, MediaUploadRequest request) {
        memberLocks.lockAccount(member.accountId());
        memberLocks.holdProfile(member.profileId());
        memberPrincipalResolver.recheck(member);
        Instant now = clock.instant();
        mediaRepository.findLimitingIssue(member.accountId(), UploadLimit.idFloor(now), UploadLimit.countedAfter(now))
                .ifPresent(oldest -> {
                    throw new ApiException(ErrorCode.MEDIA_UPLOAD_RATE_LIMITED, UploadLimit.retryAfter(oldest, now));
                });
        UUID id = mediaRepository.newId();
        String sourceKey = "members/" + id;
        SignedUpload upload = memberImageUrls.upload(sourceKey, request.contentType(), now)
                .orElseThrow(() -> new ApiException(ErrorCode.SERVICE_UNAVAILABLE));
        mediaRepository.insert(id, member.profileId(), sourceKey + ".webp", sourceKey, request.contentType(), request.sizeBytes(),
                upload.expiresAt(), now);
        return new MediaUploadView(id, "pending", new MediaUploadView.Target("PUT", upload.url(), upload.headers(), upload.expiresAt()));
    }

    /** @throws ApiException 404 NOT_FOUND */
    public MediaStatusView status(MemberPrincipal member, UUID mediaId) {
        MemberImage image = find(member, mediaId);
        String status = image.status(clock.instant());
        return new MediaStatusView(mediaId, status, image.width(), image.height(), image.errorCode(),
                status.equals("ready") ? "/media/" + mediaId + "/preview" : null);
    }

    /**
     * @return 표시용 파일의 서명 주소
     * @throws ApiException 404 NOT_FOUND, 409 MEDIA_NOT_READY, 503 SERVICE_UNAVAILABLE
     */
    public String previewUrl(MemberPrincipal member, UUID mediaId) {
        MemberImage image = find(member, mediaId);
        if (!image.ready(clock.instant())) {
            throw new ApiException(ErrorCode.MEDIA_NOT_READY);
        }
        return memberImageUrls.download(image.storageKey()).orElseThrow(() -> new ApiException(ErrorCode.SERVICE_UNAVAILABLE));
    }

    private MemberImage find(MemberPrincipal member, UUID mediaId) {
        return mediaRepository.findOwned(mediaId, member.profileId()).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    }
}
