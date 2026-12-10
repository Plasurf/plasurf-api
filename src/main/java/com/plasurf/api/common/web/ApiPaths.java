package com.plasurf.api.common.web;

/**
 * 회원 API 경로의 앞부분. 근거: plasurf-docs design/api/openapi/member.yaml servers (https://api.plasurf.com/api/v1)
 * 서블릿 context-path로 두지 않는다. 같은 이미지로 뜨는 mediaprocessor의 경로까지 바뀌기 때문이다.
 */
public final class ApiPaths {

    public static final String V1 = "/api/v1";

    private ApiPaths() {
    }
}
