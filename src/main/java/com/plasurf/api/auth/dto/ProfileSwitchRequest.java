package com.plasurf.api.auth.dto;

import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 근거: plasurf-docs design/api/openapi/member/authentication.yaml switchActiveProfile (본문 필수, profileId 필수 uuid)
 * 생략과 null은 @NotNull이 공통 400 VALIDATION_FAILED로 막는다. 정규 UUID 문자열만 받는 이유는 SignupEmailVerificationRequest.CanonicalUuidOnly에 있다.
 */
public record ProfileSwitchRequest(@NotNull @JsonDeserialize(using = SignupEmailVerificationRequest.CanonicalUuidOnly.class) UUID profileId) {
}
