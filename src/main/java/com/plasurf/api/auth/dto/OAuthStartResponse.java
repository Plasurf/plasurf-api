package com.plasurf.api.auth.dto;

/** 근거: openapi member/authentication.yaml OAuthStartResult. URL에 state가 있어 toString에서 가린다. */
public record OAuthStartResponse(String authorizationUrl) {

    @Override
    public String toString() {
        return "OAuthStartResponse[authorizationUrl=<hidden>]";
    }
}
