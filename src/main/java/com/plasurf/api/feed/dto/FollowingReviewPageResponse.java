package com.plasurf.api.feed.dto;

import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.record.dto.RepresentativeReviewView;
import java.util.List;

/**
 * 근거: plasurf-docs design/api/openapi/member/posts-and-feeds.yaml FollowingReviewPage
 *
 * @param nextCursor 다음 페이지가 없으면 null
 */
public record FollowingReviewPageResponse(List<Item> items, String nextCursor) {

    /** 홈 피드의 ReviewItem과 달리 kind가 없다(문서). */
    public record Item(PlaceSummary place, RepresentativeReviewView review) {
    }
}
