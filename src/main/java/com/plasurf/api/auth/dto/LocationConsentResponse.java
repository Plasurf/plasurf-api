package com.plasurf.api.auth.dto;

/**
 * 근거: plasurf-docs design/api/openapi/member/location-consent.yaml LocationConsent
 *
 * @param document 시행 중인 문서가 없으면 null이며 키는 남는다
 */
public record LocationConsentResponse(ConsentDocumentResponse document, boolean consented) {
}
