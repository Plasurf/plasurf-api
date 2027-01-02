package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.entity.ConsentDocumentVersion;
import java.nio.charset.StandardCharsets;
import org.springframework.web.util.UriUtils;

/** 근거: plasurf-docs design/api/openapi/member/signup.yaml ConsentDocument */
public record ConsentDocumentResponse(String code, String version, String title, String documentUrl) {

    public static ConsentDocumentResponse from(ConsentDocumentVersion document) {
        return new ConsentDocumentResponse(document.getConsentCode(), document.getVersion(), document.getTitle(),
                documentUrl(document.getConsentCode(), document.getVersion()));
    }

    /**
     * 회원 웹의 상대 경로 /legal/{code}/{version}. 근거: design/api/authentication.md "가입 진행 상태 조회"
     * 코드와 버전은 경로 조각으로 인코딩한다. 이유: 스키마가 format: uri-reference라 공백이나 /가 든 버전도 한 조각으로 남아야 한다.
     * 인코딩 방식은 문서에 없어 정했다(2026-12-10). 지금 쓰는 값(영문, 숫자, -)은 그대로 나간다.
     */
    private static String documentUrl(String code, String version) {
        return "/legal/" + UriUtils.encodePathSegment(code, StandardCharsets.UTF_8)
                + "/" + UriUtils.encodePathSegment(version, StandardCharsets.UTF_8);
    }
}
