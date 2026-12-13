package com.plasurf.api.profile.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.profile.dto.ProfileView;
import com.plasurf.api.profile.repository.MyProfileQuery;
import com.plasurf.api.profile.repository.ProfileViewQuery;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/profiles.md "다른 프로필 조회"(plasurf-docs PR #18), "프로필 응답 형식" */
@Service
@RequiredArgsConstructor
public class ProfileViewService {

    private final ProfileViewQuery profileViewQuery;
    private final MyProfileQuery myProfileQuery;

    /**
     * 자기 자신이면 GET /me/profile과 같은 판정으로 채운다: 본인은 노출 제한 중이어도 자기 프로필을 보고, 두 canView는 true다.
     * 그 사이에 프로필이 삭제되면 내 프로필 조회와 같은 409 PROFILE_UNAVAILABLE이다.
     *
     * @throws ApiException 404 NOT_FOUND(없거나 숨김), 409 PROFILE_UNAVAILABLE
     */
    @Transactional(readOnly = true)
    public ProfileView find(UUID viewerId, UUID targetId) {
        if (viewerId.equals(targetId)) {
            return myProfileQuery.findActive(viewerId).map(ProfileView::of)
                    .orElseThrow(() -> new ApiException(ErrorCode.PROFILE_UNAVAILABLE));
        }
        return profileViewQuery.findVisible(viewerId, targetId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    }

    /**
     * 관계 목록과 저장 장소 목록을 열기 전의 확인. 부르는 쪽의 트랜잭션 안에서 읽는다.
     * 근거: plasurf-docs design/api/profiles.md "팔로워와 팔로잉 목록 조회", "프로필이 저장한 장소 조회"
     *
     * @throws ApiException 404 NOT_FOUND(없거나 숨김), 403 FORBIDDEN(목록을 볼 수 없음)
     */
    public void requireListAccess(UUID viewerId, UUID targetId) {
        boolean visible = profileViewQuery.findListAccess(viewerId, targetId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        if (!visible) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
    }
}
