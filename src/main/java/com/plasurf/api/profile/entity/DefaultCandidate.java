package com.plasurf.api.profile.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.UUID;

/** 기본 프로필로 지정하려는 내 계정의 프로필. 근거: plasurf-docs design/api/profiles.md "기본 프로필 지정" */
public record DefaultCandidate(UUID id, ProfileStatus status, boolean isDefault) {

    /** @throws ApiException 409 PROFILE_UNAVAILABLE(삭제된 프로필) */
    public void requireActive() {
        if (status != ProfileStatus.ACTIVE) {
            throw new ApiException(ErrorCode.PROFILE_UNAVAILABLE);
        }
    }
}
