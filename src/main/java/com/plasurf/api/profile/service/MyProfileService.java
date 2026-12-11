package com.plasurf.api.profile.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.profile.dto.MyProfileResponse;
import com.plasurf.api.profile.repository.MyProfileQuery;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/profiles.md "내 프로필 조회" */
@Service
@RequiredArgsConstructor
public class MyProfileService {

    private final MyProfileQuery myProfileQuery;

    /**
     * 계정과 토큰 프로필 확인은 MemberPrincipalResolver가 마쳤다.
     * 그 확인과 이 조회 사이에 프로필이 삭제되면 해석기와 같은 409 PROFILE_UNAVAILABLE이다.
     */
    @Transactional(readOnly = true)
    public MyProfileResponse find(UUID profileId) {
        return myProfileQuery.findActive(profileId)
                .orElseThrow(() -> new ApiException(ErrorCode.PROFILE_UNAVAILABLE));
    }
}
