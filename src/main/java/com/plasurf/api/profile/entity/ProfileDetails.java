package com.plasurf.api.profile.entity;

import com.plasurf.api.common.json.FieldChange;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 회원이 고칠 수 있는 프로필 값 전부. 수정 전과 후를 견줘 무엇을 해야 하는지 판단한다.
 * 근거: plasurf-docs design/api/profiles.md "내 프로필 수정", design/data-model.md profiles
 * 주의: 사용자명, 닉네임, 소개가 들어 있어 로그에 통째로 찍지 않는다.
 *
 * @param username 정규화한 값
 * @param nickname 없으면 null
 * @param bio 없으면 null
 * @param photoId 없으면 null
 */
public record ProfileDetails(String username, String nickname, String bio, UUID photoId, ProfileVisibility visibility) {

    public ProfileDetails apply(ProfilePatch patch) {
        return new ProfileDetails(patch.username() == null ? username : patch.username().value(),
                changed(patch.nickname(), nickname), changed(patch.bio(), bio), changed(patch.photoId(), photoId),
                patch.visibility() == null ? visibility : patch.visibility());
    }

    /** content_version을 올릴 변경인지. 공개 설정은 조회할 때 따로 판정하는 값이라 넣지 않는다(data-model profiles). */
    public boolean contentDiffersFrom(ProfileDetails other) {
        return renamedFrom(other) || photoDiffersFrom(other) || !Objects.equals(nickname, other.nickname) || !Objects.equals(bio, other.bio);
    }

    public boolean renamedFrom(ProfileDetails other) {
        return !username.equals(other.username);
    }

    public boolean photoDiffersFrom(ProfileDetails other) {
        return !Objects.equals(photoId, other.photoId);
    }

    /** 비공개에서 공개로 바뀌었는지. 이때만 대기 요청을 자동 승인한다(product-policy "팔로우와 요청 처리"). */
    public boolean openedFrom(ProfileDetails other) {
        return other.visibility == ProfileVisibility.PRIVATE && visibility == ProfileVisibility.PUBLIC;
    }

    /** 사진이 없으면 빈 목록 */
    public List<UUID> photos() {
        return photoId == null ? List.of() : List.of(photoId);
    }

    private static <T> T changed(FieldChange<T> change, T current) {
        return change == null ? current : change.value();
    }
}
