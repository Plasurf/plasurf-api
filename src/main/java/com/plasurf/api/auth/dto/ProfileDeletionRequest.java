package com.plasurf.api.auth.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 근거: plasurf-docs design/api/openapi/member/profiles.yaml ProfileDeletionRequest. 코드와 UUID를 좁게 받는 이유는 SignupEmailVerificationRequest에 있다.
 *
 * @param replacementDefaultProfileId 기본 프로필을 지울 때만 필요하다. 생략은 null로 받고 null을 보내면 400이다(계약은 생략만 허용)
 */
public record ProfileDeletionRequest(
        @NotNull @JsonDeserialize(using = SignupEmailVerificationRequest.CanonicalUuidOnly.class) UUID challengeId,
        @NotNull @Pattern(regexp = "[0-9]{6}") @JsonDeserialize(using = SignupEmailVerificationRequest.StringTokenOnly.class) String code,
        @JsonDeserialize(using = SessionRefreshRequest.OmittableUuid.class) UUID replacementDefaultProfileId) {

    /** 기본 toString은 코드를 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "ProfileDeletionRequest[challengeId=" + challengeId + ", code=<hidden>]";
    }
}
