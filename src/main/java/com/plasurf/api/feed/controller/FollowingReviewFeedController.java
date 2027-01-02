package com.plasurf.api.feed.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.feed.dto.FollowingReviewPageResponse;
import com.plasurf.api.feed.service.FollowingReviewFeedService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/posts-and-feeds.yaml listFollowingReviewFeed, design/api/feed-and-posts.md "지인 리뷰 피드 조회" */
@RestController
@RequiredArgsConstructor
public class FollowingReviewFeedController {

    private final FollowingReviewFeedService followingReviewFeedService;

    /** 검사 순서: 인증(401) → limit → cursor. 같은 쿼리를 여러 번 보내면 400(QueryParams). 응답은 열람자마다 달라 캐시 금지다. */
    @GetMapping(ApiPaths.V1 + "/feed/following-reviews")
    public ResponseEntity<FollowingReviewPageResponse> list(MemberPrincipal member, HttpServletRequest request) {
        PageLimit limit = PageLimit.parse(QueryParams.single(request, "limit"));
        String cursor = QueryParams.single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(followingReviewFeedService.list(member.profileId(), cursor, limit));
    }
}
