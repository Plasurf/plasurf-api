package com.plasurf.api.auth.dto;

import jakarta.validation.constraints.NotEmpty;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 근거: plasurf-docs design/api/openapi/member/location-consent.yaml (version: type string, minLength 1)
 * 공백만 있는 값은 형식 오류가 아니라 시행 중인 버전과 다른 값(409)이라 @NotBlank를 쓰지 않는다.
 */
public record LocationConsentRequest(
        @NotEmpty @JsonDeserialize(using = SignupEmailVerificationRequest.StringTokenOnly.class) String version) {
}
