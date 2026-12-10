package com.plasurf.api.common.web;

/**
 * 인증 응답, 열람 범위에 따라 달라지는 응답, 오류 응답의 Cache-Control 값.
 * 근거: plasurf-docs design/api/README.md "기본 주소와 인증", design/api/openapi/common.yaml PrivateNoStore
 * 문서가 const로 정한 순서 그대로 쓴다. Spring CacheControl은 "no-store, private" 순서로 만든다.
 */
public final class CacheHeaders {

    public static final String PRIVATE_NO_STORE = "private, no-store";

    private CacheHeaders() {
    }
}
