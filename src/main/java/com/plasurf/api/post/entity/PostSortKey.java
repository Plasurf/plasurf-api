package com.plasurf.api.post.entity;

import com.plasurf.api.common.page.CursorKeys;
import java.time.Instant;
import java.util.UUID;

/**
 * 장소 게시글 목록의 커서에 담는 정렬 키. 이 키보다 뒤(더 오래됐거나, 같은 시각이면 ID가 작은) 게시글이 다음 페이지다.
 * 근거: plasurf-docs design/api/feed-and-posts.md "장소 게시글 목록 조회"(작성 시각 내림차순, 같으면 게시글 ID 내림차순)
 *
 * @param createdAt posts.created_at. 수정해도 바뀌지 않아 글을 고쳐도 목록 위치가 그대로다
 */
public record PostSortKey(Instant createdAt, UUID id) {

    /** 커서에서 읽을 때 DB에 넘길 수 없는 시각은 거절한다(400 INVALID_CURSOR). */
    public PostSortKey {
        CursorKeys.requireStorable(createdAt);
    }
}
