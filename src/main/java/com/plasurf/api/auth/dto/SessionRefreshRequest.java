package com.plasurf.api.auth.dto;

import java.util.UUID;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 근거: plasurf-docs design/api/openapi/member/authentication.yaml refreshSession (본문 필수, profileId uuid 생략 가능)
 * profileId를 생략하면 기본 프로필을 쓴다. 정규 UUID 문자열만 받는 이유는 SignupEmailVerificationRequest.CanonicalUuidOnly에 있다.
 */
public record SessionRefreshRequest(@JsonDeserialize(using = SignupEmailVerificationRequest.CanonicalUuidOnly.class) UUID profileId) {
}
