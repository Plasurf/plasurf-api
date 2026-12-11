package com.plasurf.api.profile.dto;

import java.util.UUID;

/**
 * 다른 프로필을 가리키는 ProfileRef. 근거: plasurf-docs design/api/openapi/member/components.yaml ProfileRef
 * auth.dto.MyProfilesResponse.Item은 isDefault가 더 있어 따로 둔다.
 *
 * @param nickname 없으면 null
 * @param photo 프로필 사진이 없으면 null
 */
public record ProfileRef(UUID id, String username, String nickname, ProfilePhoto photo) {

    /** @param photoMediaId profiles.photo_media_id. 없으면 null */
    public static ProfileRef of(UUID id, String username, String nickname, UUID photoMediaId) {
        return new ProfileRef(id, username, nickname, photoMediaId == null ? null : ProfilePhoto.of(id, photoMediaId));
    }
}
