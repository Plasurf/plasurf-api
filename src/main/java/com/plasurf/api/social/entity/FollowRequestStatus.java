package com.plasurf.api.social.entity;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 팔로우 요청 상태. DB 값(follow_requests.status)은 이름 그대로, 응답 값은 apiValue다. DB의 CANCELED는 응답의 cancelled다.
 * 근거: plasurf-docs design/data-model.md "follow_requests", design/api/social.md "관계 상태와 요청 처리",
 *       design/api/openapi/member/social.yaml FollowRequest.status
 */
public enum FollowRequestStatus {

    PENDING("pending"),
    APPROVED("approved"),
    REJECTED("rejected"),
    CANCELED("cancelled");

    private final String apiValue;

    FollowRequestStatus(String apiValue) {
        this.apiValue = apiValue;
    }

    @JsonValue
    public String apiValue() {
        return apiValue;
    }
}
