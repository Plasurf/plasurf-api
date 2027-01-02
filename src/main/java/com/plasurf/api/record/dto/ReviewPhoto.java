package com.plasurf.api.record.dto;

import java.util.UUID;

/**
 * 대표 리뷰 사진의 MediaRef. accessPath는 회원 API 기본 주소(/api/v1) 뒤에 붙는 대표 리뷰 사진 열람 경로다.
 * 근거: plasurf-docs design/api/places-and-records.md "대표 리뷰 사진 열람", "파일 전송과 열람 순서"(MediaRef), openapi/member/images.yaml
 */
public record ReviewPhoto(UUID id, String accessPath) {

    public static ReviewPhoto of(UUID reviewId, UUID mediaId) {
        return new ReviewPhoto(mediaId, "/representative-reviews/" + reviewId + "/photos/" + mediaId);
    }
}
