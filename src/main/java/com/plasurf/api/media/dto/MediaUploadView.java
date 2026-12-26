package com.plasurf.api.media.dto;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** 근거: plasurf-docs openapi member/images.yaml MediaUpload, common.yaml UploadTarget */
public record MediaUploadView(UUID mediaId, String status, Target upload) {

    public record Target(String method, String url, Map<String, String> headers, Instant expiresAt) {
    }
}
