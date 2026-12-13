package com.plasurf.api.social.entity;

import com.plasurf.api.profile.dto.ProfileRef;
import com.plasurf.api.common.page.CursorKeys;
import java.time.Instant;
import java.util.UUID;

/**
 * 친한 친구 목록, 차단 목록의 항목 하나: 상대 프로필의 표시 정보와 정렬 시각.
 * 근거: plasurf-docs design/api/social.md "목록"(친한 친구는 지정 시각, 차단은 차단 시각 내림차순, 같으면 프로필 ID 내림차순)
 *
 * @param nickname 없으면 null
 * @param photoMediaId 사진이 없으면 null
 * @param listedAt 지정 시각(follows.close_friend_at) 또는 차단 시각(profile_blocks.created_at)
 */
public record ListedProfile(UUID id, String username, String nickname, UUID photoMediaId, Instant listedAt) {

    /** 목록 응답에 넣는 ProfileRef. 정렬 시각은 응답에 없다. */
    public ProfileRef toRef() {
        return ProfileRef.of(id, username, nickname, photoMediaId);
    }

    public SortKey sortKey() {
        return new SortKey(listedAt, id);
    }

    /**
     * 커서에 담는 정렬 키. 이 키보다 뒤(더 오래됐거나, 같은 시각이면 프로필 id가 작은) 항목이 다음 페이지다.
     * 커서에서 읽을 때 DB에 넘길 수 없는 시각은 생성자가 거절한다(400 INVALID_CURSOR, CursorKeys).
     */
    public record SortKey(Instant listedAt, UUID id) {

        public SortKey {
            CursorKeys.requireStorable(listedAt);
        }
    }
}
