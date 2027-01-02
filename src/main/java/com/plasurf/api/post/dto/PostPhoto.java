package com.plasurf.api.post.dto;

import java.util.UUID;

/**
 * 게시글 사진의 MediaRef. accessPath는 회원 API 기본 주소(/api/v1) 뒤에 붙는 게시글 사진 열람 경로다.
 * 근거: plasurf-docs design/api/places-and-records.md "게시글 사진 열람", "파일 전송과 열람 순서"(MediaRef), openapi/member/images.yaml
 */
public record PostPhoto(UUID id, String accessPath) {

    public static PostPhoto of(UUID postId, UUID mediaId) {
        return new PostPhoto(mediaId, "/posts/" + postId + "/photos/" + mediaId);
    }
}
