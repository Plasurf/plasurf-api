package com.plasurf.api.auth.dto;

import java.time.Instant;

/** 근거: plasurf-docs design/api/openapi/common.yaml LinkStatus */
public record LinkStatusResponse(Instant expiresAt) {
}
