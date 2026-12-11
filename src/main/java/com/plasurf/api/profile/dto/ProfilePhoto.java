package com.plasurf.api.profile.dto;

import java.util.UUID;

/**
 * 프로필 사진의 MediaRef. accessPath는 회원 API 기본 주소(/api/v1) 뒤에 붙는 경로다.
 * 근거: plasurf-docs design/api/openapi/member/components.yaml MediaRef, design/api/places-and-records.md MediaRef
 */
public record ProfilePhoto(UUID id, String accessPath) {

    public static ProfilePhoto of(UUID profileId, UUID mediaId) {
        return new ProfilePhoto(mediaId, "/profiles/" + profileId + "/photo/" + mediaId);
    }
}
