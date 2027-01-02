package com.plasurf.api.feed.entity;

import com.plasurf.api.common.page.CursorKeys;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;

/**
 * 홈 피드의 한 줄: 무엇(게시글 또는 대표 리뷰)이 언제 활동했는가. 내용은 따로 읽는다.
 * 근거: plasurf-docs design/api/feed-and-posts.md "피드 정렬과 하이라이트", design/data-model.md "공개 조회·피드·지도",
 *       policies/product-policy.md "홈 피드"
 *
 * @param id 게시글이면 posts.id, 리뷰면 profile_places.review_id
 * @param activityAt 게시글은 posts.created_at, 리뷰는 profile_places.review_updated_at
 */
public record FeedEntry(Kind kind, UUID id, Instant activityAt) {

    public SortKey sortKey() {
        return new SortKey(activityAt, kind.code(), id);
    }

    /**
     * @param code 응답의 kind 값이자 커서에 담는 값
     * @param order 같은 시각에서의 순서. 큰 쪽이 먼저다(게시글 우선)
     */
    public enum Kind {
        POST("post", 1), REVIEW("review", 0);

        private final String code;
        private final int order;

        Kind(String code, int order) {
            this.code = code;
            this.order = order;
        }

        public String code() {
            return code;
        }

        public int order() {
            return order;
        }

        /** @throws IllegalArgumentException 정한 두 값이 아니면(대소문자가 달라도) */
        public static Kind ofCode(String code) {
            return Arrays.stream(values()).filter(kind -> kind.code.equals(code)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("알 수 없는 피드 항목 종류"));
        }
    }

    /**
     * 커서에 담는 정렬 키(활동 시각 내림차순, 같으면 게시글 우선, 같은 종류 안에서는 id 내림차순). 이 키보다 뒤의 항목이 다음 페이지다.
     * 생성자가 저장할 수 없는 시각(CursorKeys)과 정한 두 값 밖의 kind를 거절한다. 커서에서 읽을 때 던지면 400 INVALID_CURSOR다.
     * kind를 enum이 아니라 문자열로 둔 이유: 코덱이 읽은 키를 다시 JSON으로 만들어 커서 안의 키와 대조한다(CursorCodec).
     *   enum은 숫자 순번도 읽어 들이는데, 문자열이면 다른 모양은 처음부터 Fail coercion과 생성자 검사에서 막힌다.
     */
    public record SortKey(Instant activityAt, String kind, UUID id) {

        public SortKey {
            CursorKeys.requireStorable(activityAt);
            if (kind != null) {
                Kind.ofCode(kind);
            }
        }

        public Kind kindValue() {
            return Kind.ofCode(kind);
        }
    }
}
