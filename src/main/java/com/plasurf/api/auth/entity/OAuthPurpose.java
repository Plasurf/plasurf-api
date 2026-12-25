package com.plasurf.api.auth.entity;

/** 인증 시도의 용도. 근거: plasurf-docs design/data-model.md member_oauth_requests */
public enum OAuthPurpose {
    SIGN_IN,
    LINK
}
