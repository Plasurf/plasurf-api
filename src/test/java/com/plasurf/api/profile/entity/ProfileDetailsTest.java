package com.plasurf.api.profile.entity;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.json.FieldChange;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/data-model.md profiles(내용 버전), policies/product-policy.md "팔로우와 요청 처리"(비공개 → 공개) */
@DisplayName("프로필 수정의 판단")
class ProfileDetailsTest {

    private static final ProfileDetails CURRENT = new ProfileDetails("name", "닉", "소개", UUID.randomUUID(), ProfileVisibility.PRIVATE);

    private static ProfilePatch patch(String username, FieldChange<String> nickname, FieldChange<String> bio, FieldChange<UUID> photoId,
            ProfileVisibility visibility) {
        return new ProfilePatch(username == null ? null : new Username(username), nickname, bio, photoId, visibility);
    }

    @Test
    @DisplayName("보내지 않은 필드는 유지하고 null로 보낸 필드는 지운다")
    void appliesPatch() {
        ProfileDetails next = CURRENT.apply(patch(null, new FieldChange<>(null), null, null, null));

        assertThat(next).isEqualTo(new ProfileDetails("name", null, "소개", CURRENT.photoId(), ProfileVisibility.PRIVATE));
    }

    @Test
    @DisplayName("사용자명, 닉네임, 소개, 사진은 하나만 달라도 내용이 바뀐 것이고 공개 설정은 아니다")
    void contentExcludesVisibility() {
        assertThat(CURRENT.apply(patch("other", null, null, null, null)).contentDiffersFrom(CURRENT)).isTrue();
        assertThat(CURRENT.apply(patch(null, new FieldChange<>("새"), null, null, null)).contentDiffersFrom(CURRENT)).isTrue();
        assertThat(CURRENT.apply(patch(null, null, new FieldChange<>(null), null, null)).contentDiffersFrom(CURRENT)).isTrue();
        assertThat(CURRENT.apply(patch(null, null, null, new FieldChange<>(null), null)).contentDiffersFrom(CURRENT)).isTrue();
        assertThat(CURRENT.apply(patch(null, null, null, null, ProfileVisibility.PUBLIC)).contentDiffersFrom(CURRENT)).isFalse();
    }

    @Test
    @DisplayName("비공개에서 공개로 바뀔 때만 공개 전환이다")
    void opensOnlyFromPrivate() {
        ProfileDetails opened = CURRENT.apply(patch(null, null, null, null, ProfileVisibility.PUBLIC));

        assertThat(opened.openedFrom(CURRENT)).isTrue();
        assertThat(opened.openedFrom(opened)).isFalse();
        assertThat(CURRENT.openedFrom(opened)).isFalse();
        assertThat(CURRENT.openedFrom(CURRENT)).isFalse();
    }
}
