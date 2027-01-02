package com.plasurf.api.common.web;

/**
 * 응답의 Cache-Control 값. 문서가 const로 정한 순서 그대로 쓴다. Spring CacheControl은 "no-store, private" 순서로 만든다.
 */
public final class CacheHeaders {

    /**
     * 인증 응답, 열람 범위에 따라 달라지는 응답, 오류 응답.
     * 근거: plasurf-docs design/api/README.md "기본 주소와 인증", design/api/openapi/common.yaml PrivateNoStore
     */
    public static final String PRIVATE_NO_STORE = "private, no-store";

    /** 버전별로 고정된 동의 문서 원문의 성공 응답. 근거: plasurf-docs design/api/authentication.md "동의 문서 원문 조회" */
    public static final String PUBLIC_ONE_HOUR = "public, max-age=3600";

    private CacheHeaders() {
    }
}
