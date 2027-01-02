package com.plasurf.api.post.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.post.entity.PostContent;
import com.plasurf.api.profile.dto.ProfileRef;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 게시글(Post). 근거: plasurf-docs design/api/openapi/member/posts-and-feeds.yaml Post, design/api/feed-and-posts.md "게시글 응답 형식"
 *
 * @param text 본문이 없으면 null
 * @param version posts.content_version의 문자열 표현(ContentVersion)
 * @param restricted 이 글에 종료되지 않은 노출 제한이 직접 걸려 있는가. 작성자에게만 주고(문서), 다른 회원이면 null로 두어 필드를 뺀다
 */
public record PostView(UUID id, PlaceSummary place, ProfileRef author, String text, List<PostPhoto> photos, Instant createdAt,
        Instant updatedAt, String version, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean restricted) {

    /**
     * 다른 회원의 글만 나오는 목록(홈 피드)에서 쓴다. 홈 피드에는 자기 글이 없다(자기 팔로우 불가: data-model follows).
     */
    public static PostView of(PostContent post, PlaceSummary place) {
        return of(post, place, null);
    }

    /** @param restricted 작성자 자신이 읽을 때의 노출 제한 여부. 작성자가 아니면 null(ReadablePost) */
    public static PostView of(PostContent post, PlaceSummary place, Boolean restricted) {
        return new PostView(post.id(), place,
                ProfileRef.of(post.author().id(), post.author().username(), post.author().nickname(), post.author().photoMediaId()),
                post.body(), post.photoMediaIds().stream().map(media -> PostPhoto.of(post.id(), media)).toList(),
                post.createdAt(), post.updatedAt(), Long.toString(post.contentVersion()), restricted);
    }
}
