package com.plasurf.api.profile.dto;

import java.util.UUID;

/**
 * 다른 프로필을 가리키는 ProfileRef. 근거: plasurf-docs design/api/openapi/member/components.yaml ProfileRef
 * 주의: 같은 모양이 social.dto.NotificationPageResponse.ProfileRef, auth.dto.MyProfilesResponse에도 있다. 합치기는 별도 후속이다(G2 노트).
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
