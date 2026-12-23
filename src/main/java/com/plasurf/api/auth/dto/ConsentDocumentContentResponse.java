package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.entity.ConsentDocumentVersion;

/** 근거: plasurf-docs design/api/openapi/member/signup.yaml ConsentDocumentContent */
public record ConsentDocumentContentResponse(String code, String version, String title, String content) {

    public static ConsentDocumentContentResponse of(ConsentDocumentVersion document, String content) {
        return new ConsentDocumentContentResponse(document.getConsentCode(), document.getVersion(), document.getTitle(), content);
    }
}
