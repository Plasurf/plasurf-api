package com.plasurf.api.social.entity;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 알림 종류. DB 값(notifications.kind)은 이름 그대로, 응답 값은 apiValue다.
 * 근거: plasurf-docs design/data-model.md "notifications", design/api/openapi/member/social.yaml Notification.kind
 */
public enum NotificationKind {

    FOLLOW_REQUEST_RECEIVED("followRequestReceived"),
    FOLLOW_REQUEST_APPROVED("followRequestApproved"),
    FOLLOWER_ADDED("followerAdded");

    private final String apiValue;

    NotificationKind(String apiValue) {
        this.apiValue = apiValue;
    }

    @JsonValue
    public String apiValue() {
        return apiValue;
    }
}
