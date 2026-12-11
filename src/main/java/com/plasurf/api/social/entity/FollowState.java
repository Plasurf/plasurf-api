package com.plasurf.api.social.entity;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 현재 프로필에서 대상 프로필을 향하는 팔로우 상태. 응답 값은 apiValue다.
 * 근거: plasurf-docs design/api/openapi/member/social.yaml FollowState, FollowResult.follow
 */
public enum FollowState {

    NONE("none"),
    REQUESTED("requested"),
    FOLLOWING("following");

    private final String apiValue;

    FollowState(String apiValue) {
        this.apiValue = apiValue;
    }

    @JsonValue
    public String apiValue() {
        return apiValue;
    }
}
