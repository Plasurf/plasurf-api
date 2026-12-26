package com.plasurf.api.post.controller;

import com.plasurf.api.common.json.JsonBody;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.post.dto.PostCreation;
import com.plasurf.api.post.dto.PostPageResponse;
import com.plasurf.api.post.dto.PostView;
import com.plasurf.api.post.dto.PostWriteRequest;
import com.plasurf.api.post.service.PostReadService;
import com.plasurf.api.post.service.PostWriteService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * 근거: plasurf-docs design/api/feed-and-posts.md "게시글 상세 조회", "장소 게시글 목록 조회", "장소 게시글 작성",
 *       "게시글 수정", "게시글 삭제", openapi member/posts-and-feeds.yaml getPost, listPlacePosts, createPlacePost, updatePost, deletePost,
 *       design/api/places-and-records.md "게시글 사진 열람", openapi member/images.yaml downloadPostPhoto. 응답은 열람자마다 달라 캐시 금지다.
 */
@RestController
@RequiredArgsConstructor
public class PostController {

    private final PostReadService postReadService;
    private final PostWriteService postWriteService;
    private final JsonMapper jsonMapper;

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

    /**
     * 검사 순서: 인증(401) → Idempotency-Key와 본문 형식(400) → 이후는 PostWriteService.create. 새 글이면 201, 같은 키의 기존 글이면 200이다.
     * 본문을 바이트로 받는 이유와 Content-Type 오류는 JsonBody를 따른다.
     */
    @PostMapping(ApiPaths.V1 + "/places/{placeId}/posts")
    public ResponseEntity<PostView> create(MemberPrincipal member, @PathVariable UUID placeId, HttpServletRequest request,
            @RequestBody(required = false) byte[] body, @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType)
            throws HttpMediaTypeNotSupportedException {
        String key = PostWriteRequest.key(request);
        JsonBody.require(body, contentType);
        PostCreation result = postWriteService.create(member, placeId, key, PostWriteRequest.parseCreate(jsonMapper, body));
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(result.post());
    }

    /** 검사 순서: 인증(401) → 본문 형식(400) → 이후는 PostWriteService.update. */
    @PatchMapping(ApiPaths.V1 + "/posts/{postId}")
    public ResponseEntity<PostView> update(MemberPrincipal member, @PathVariable UUID postId, @RequestBody(required = false) byte[] body,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType) throws HttpMediaTypeNotSupportedException {
        JsonBody.require(body, contentType);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(postWriteService.update(member, postId, PostWriteRequest.parseUpdate(jsonMapper, body)));
    }

    @DeleteMapping(ApiPaths.V1 + "/posts/{postId}")
    public ResponseEntity<Void> delete(MemberPrincipal member, @PathVariable UUID postId) {
        postWriteService.delete(member, postId);
        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .build();
    }

    @GetMapping(ApiPaths.V1 + "/posts/{postId}/photos/{mediaId}")
    public ResponseEntity<Void> photo(MemberPrincipal member, @PathVariable UUID postId, @PathVariable UUID mediaId) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.LOCATION, postReadService.photoUrl(member.profileId(), postId, mediaId))
                .build();
    }
}
