package com.plasurf.api.post.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.post.dto.PostPageResponse;
import com.plasurf.api.post.dto.PostView;
import com.plasurf.api.post.service.PostReadService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/feed-and-posts.md "게시글 상세 조회", "장소 게시글 목록 조회",
 *       openapi member/posts-and-feeds.yaml getPost, listPlacePosts. 응답은 열람자마다 달라 캐시 금지다.
 */
@RestController
@RequiredArgsConstructor
public class PostController {

    private final PostReadService postReadService;

    @GetMapping(ApiPaths.V1 + "/posts/{postId}")
    public ResponseEntity<PostView> find(MemberPrincipal member, @PathVariable UUID postId) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(postReadService.find(member.profileId(), postId));
    }

    /** 검사 순서: 인증(401) → limit → cursor → 장소(404)(문서). 같은 쿼리를 여러 번 보내면 400(QueryParams). */
    @GetMapping(ApiPaths.V1 + "/places/{placeId}/posts")
    public ResponseEntity<PostPageResponse> listByPlace(MemberPrincipal member, @PathVariable UUID placeId, HttpServletRequest request) {
        PageLimit limit = PageLimit.parse(QueryParams.single(request, "limit"));
        String cursor = QueryParams.single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(postReadService.listByPlace(member.profileId(), placeId, cursor, limit));
    }
}
