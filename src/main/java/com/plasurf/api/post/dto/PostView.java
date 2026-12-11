package com.plasurf.api.post.dto;

import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.post.entity.PostContent;
import com.plasurf.api.profile.dto.ProfileRef;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 다른 회원이 읽는 게시글(Post). 근거: plasurf-docs design/api/openapi/member/posts-and-feeds.yaml Post, design/api/feed-and-posts.md "게시글 응답 형식"
 *
 * restricted는 넣지 않는다. 작성자에게만 주는 필드이고(문서), 이 형식을 쓰는 목록(홈 피드)에는 작성자 자신의 글이 나오지 않는다
 * (자기 팔로우 불가: data-model follows, 제한 콘텐츠는 다른 회원에게 숨김: product-policy "삭제·차단·노출 제한").
 * 작성자 본인의 응답이 필요해지면 그 API에서 따로 만든다.
 *
 * @param text 본문이 없으면 null
 * @param version posts.content_version의 문자열 표현(ContentVersion)
 */
public record PostView(UUID id, PlaceSummary place, ProfileRef author, String text, List<PostPhoto> photos, Instant createdAt,
        Instant updatedAt, String version) {

    public static PostView of(PostContent post, PlaceSummary place) {
        return new PostView(post.id(), place,
                ProfileRef.of(post.author().id(), post.author().username(), post.author().nickname(), post.author().photoMediaId()),
                post.body(), post.photoMediaIds().stream().map(media -> PostPhoto.of(post.id(), media)).toList(),
                post.createdAt(), post.updatedAt(), Long.toString(post.contentVersion()));
    }
}
