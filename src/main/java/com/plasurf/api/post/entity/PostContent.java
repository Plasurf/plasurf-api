package com.plasurf.api.post.entity;

import com.plasurf.api.profile.entity.Author;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 게시글 하나의 내용. 근거: plasurf-docs design/data-model.md posts, post_photos
 *
 * @param body 본문이 없으면 null
 * @param contentVersion posts.content_version
 * @param photoMediaIds 표시 순서대로
 */
public record PostContent(UUID id, UUID placeId, Author author, String body, long contentVersion, Instant createdAt, Instant updatedAt,
        List<UUID> photoMediaIds) {
}
