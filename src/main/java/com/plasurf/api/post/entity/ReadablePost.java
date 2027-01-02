package com.plasurf.api.post.entity;

/**
 * 현재 프로필이 읽을 수 있다고 판정한 게시글. 내용은 따로 읽는다.
 *
 * @param key 정렬 키이자 게시글 ID
 * @param restricted 작성자 자신이면 이 글에 종료되지 않은 노출 제한이 직접 걸려 있는가. 작성자가 아니면 null
 *                   (작성자에게만 주는 값이다: plasurf-docs design/api/feed-and-posts.md "게시글 응답 형식")
 */
public record ReadablePost(PostSortKey key, Boolean restricted) {
}
