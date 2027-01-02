package com.plasurf.api.feed.dto;

import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.post.dto.PostView;
import com.plasurf.api.record.dto.RepresentativeReviewView;
import java.util.List;

/**
 * 근거: plasurf-docs design/api/openapi/member/posts-and-feeds.yaml HomeFeedPage, FeedItem
 *
 * @param nextCursor 다음 페이지가 없으면 null
 */
public record HomeFeedPageResponse(List<FeedItem> items, String nextCursor) {

    /** FeedItem: { kind: "post", post } 또는 { kind: "review", place, review } */
    public sealed interface FeedItem permits PostItem, ReviewItem {
    }

    public record PostItem(String kind, PostView post) implements FeedItem {

        public static PostItem of(PostView post) {
            return new PostItem("post", post);
        }
    }

    /** @param place 리뷰 카드의 '가고 싶어요'는 place.viewer.visitStatus로 표시한다(feed-and-posts.md "피드 정렬과 하이라이트") */
    public record ReviewItem(String kind, PlaceSummary place, RepresentativeReviewView review) implements FeedItem {

        public static ReviewItem of(PlaceSummary place, RepresentativeReviewView review) {
            return new ReviewItem("review", place, review);
        }
    }
}
