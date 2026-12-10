package com.plasurf.api.auth.dto;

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
    public record Item(UUID id, String username, String nickname, Photo photo, boolean isDefault) {
    }

    /**
     * 회원 첨부 MediaRef. accessPath는 회원 API 기본 주소(/api/v1) 뒤에 붙는 경로다(design/api/places-and-records.md MediaRef).
     */
    public record Photo(UUID id, String accessPath) {

        public static Photo ofProfile(UUID profileId, UUID mediaId) {
            return new Photo(mediaId, "/profiles/" + profileId + "/photo/" + mediaId);
        }
    }
}
