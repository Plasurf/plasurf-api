package com.plasurf.api.post.dto;

/** @param created 새로 만들었으면 true(201), 같은 작성 키의 기존 글이면 false(200) */
public record PostCreation(PostView post, boolean created) {
}
