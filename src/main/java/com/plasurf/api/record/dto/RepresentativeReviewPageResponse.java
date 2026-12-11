package com.plasurf.api.record.dto;

import java.util.List;

/**
 * 근거: plasurf-docs design/api/openapi/member/records.yaml RepresentativeReviewPage
 *
 * @param nextCursor 다음 페이지가 없으면 null. 작성자 지정 조회는 늘 null
 */
public record RepresentativeReviewPageResponse(List<RepresentativeReviewView> items, String nextCursor) {
}
