package com.plasurf.api.post.dto;

import java.util.List;

/**
 * 근거: plasurf-docs design/api/openapi/member/posts-and-feeds.yaml PostPage
 *
 * @param nextCursor 다음 페이지가 없으면 null
 */
public record PostPageResponse(List<PostView> items, String nextCursor) {
}
