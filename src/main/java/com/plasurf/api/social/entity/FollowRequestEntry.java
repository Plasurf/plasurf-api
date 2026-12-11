package com.plasurf.api.social.entity;

import com.plasurf.api.common.page.CursorKeys;
import java.time.Instant;
import java.util.UUID;

/**
 * 응답으로 보여 줄 팔로우 요청 한 건과 양쪽 프로필의 표시 정보.
 * 근거: plasurf-docs design/api/social.md "관계 상태와 요청 처리"(FollowRequest는 id, from, to, status, createdAt), "목록"
 */
public record FollowRequestEntry(UUID id, Party from, Party to, FollowRequestStatus status, Instant createdAt) {

    /** 목록 정렬 키(접수 시각 내림차순, 같으면 요청 ID 내림차순). 다음 페이지 커서에 담는다. */
    public SortKey sortKey() {
        return new SortKey(createdAt, id);
    }

    /** @param nickname 없으면 null @param photoMediaId 사진이 없으면 null */
    public record Party(UUID id, String username, String nickname, UUID photoMediaId) {
    }

    /**
     * 커서에 담는 정렬 키. 이 키보다 뒤(더 오래됐거나, 같은 시각이면 id가 작은) 요청이 다음 페이지다.
     * 커서에서 읽을 때 DB에 넘길 수 없는 시각은 생성자가 거절한다(400 INVALID_CURSOR, CursorKeys).
     */
    public record SortKey(Instant createdAt, UUID id) {

        public SortKey {
            CursorKeys.requireStorable(createdAt);
        }
    }
}
