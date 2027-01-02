package com.plasurf.api.record.entity;

import com.plasurf.api.common.page.CursorKeys;
import java.time.Instant;
import java.util.UUID;

/**
 * 지인 리뷰 목록의 커서에 담는 정렬 키. 이 키보다 뒤(더 오래 전에 바뀌었거나, 같으면 리뷰 ID가 작은) 리뷰가 다음 페이지다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소의 대표 리뷰 목록 조회", design/api/feed-and-posts.md "지인 리뷰 피드 조회"
 *       (마지막 내용 변경 시각 내림차순, 같으면 리뷰 ID 내림차순)
 *
 * @param updatedAt profile_places.review_updated_at
 */
public record ReviewSortKey(Instant updatedAt, UUID id) {

    /** 커서에서 읽을 때 DB에 넘길 수 없는 시각은 거절한다(400 INVALID_CURSOR). */
    public ReviewSortKey {
        CursorKeys.requireStorable(updatedAt);
    }
}
