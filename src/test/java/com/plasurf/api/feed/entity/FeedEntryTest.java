package com.plasurf.api.feed.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.page.CursorKeys;
import com.plasurf.api.feed.entity.FeedEntry.Kind;
import com.plasurf.api.feed.entity.FeedEntry.SortKey;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/api/feed-and-posts.md "피드 정렬과 하이라이트"(게시글 우선, 커서에도 같은 정렬 키) */
@DisplayName("홈 피드 항목과 정렬 키")
class FeedEntryTest {

    private static final Instant AT = Instant.parse("2026-12-12T03:00:00Z");

    @Test
    @DisplayName("정렬 키는 활동 시각, 응답과 같은 kind 문자열, 콘텐츠 ID다")
    void sortKeyCarriesKindCode() {
        UUID id = UUID.randomUUID();

        SortKey key = new FeedEntry(Kind.REVIEW, id, AT).sortKey();

        assertThat(key).isEqualTo(new SortKey(AT, "review", id));
        assertThat(key.kindValue()).isEqualTo(Kind.REVIEW);
    }

    @Test
    @DisplayName("같은 시각에서는 게시글이 리뷰보다 먼저다(순서 값이 크다)")
    void postComesFirst() {
        assertThat(Kind.POST.order()).isGreaterThan(Kind.REVIEW.order());
    }

    @Test
    @DisplayName("kind는 post, review만 받는다. 대소문자가 다르거나 다른 값이면 거절한다")
    void rejectsUnknownKind() {
        for (String kind : List.of("POST", "Review", "posts", "", " post")) {
            assertThatThrownBy(() -> new SortKey(AT, kind, UUID.randomUUID())).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("저장할 수 없는 시각은 거절하고 범위의 양 끝은 받는다")
    void timeRange() {
        assertThatThrownBy(() -> new SortKey(CursorKeys.MAX_TIME.plusNanos(1), "post", UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SortKey(CursorKeys.MIN_TIME.minusNanos(1), "post", UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(new SortKey(CursorKeys.MAX_TIME, "post", UUID.randomUUID()).activityAt()).isEqualTo(CursorKeys.MAX_TIME);
        assertThat(new SortKey(CursorKeys.MIN_TIME, "review", UUID.randomUUID()).activityAt()).isEqualTo(CursorKeys.MIN_TIME);
    }
}
