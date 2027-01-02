package com.plasurf.api.feed.dto;

import java.util.List;

/** 근거: plasurf-docs design/api/openapi/member/posts-and-feeds.yaml MapHighlights */
public record MapHighlightsResponse(List<MapHighlight> items, boolean truncated) {
}
