package com.plasurf.api.media.dto;

import java.util.UUID;

/** 값이 없는 필드도 null로 보낸다. 근거: plasurf-docs openapi member/images.yaml MediaStatus */
public record MediaStatusView(UUID mediaId, String status, Integer width, Integer height, String errorCode, String previewPath) {
}
