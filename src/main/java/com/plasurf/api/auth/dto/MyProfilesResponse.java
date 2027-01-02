package com.plasurf.api.auth.dto;

import com.plasurf.api.profile.dto.ProfilePhoto;
import java.util.List;
import java.util.UUID;

/**
 * 근거: plasurf-docs design/api/openapi/member/profiles.yaml listMyProfiles, AccountProfile(ProfileRef + isDefault), components.yaml MediaRef
 *
 * @param items 계정의 활성 프로필. 기본 프로필이 먼저, 나머지는 만든 순서(design/api/authentication.md "내 계정의 프로필 목록 조회")
 */
public record MyProfilesResponse(List<Item> items) {

    /**
     * @param nickname 없으면 null
     * @param photo 사진이 없으면 null
     */
    public record Item(UUID id, String username, String nickname, ProfilePhoto photo, boolean isDefault) {
    }
}
