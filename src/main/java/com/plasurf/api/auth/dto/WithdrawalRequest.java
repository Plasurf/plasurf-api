package com.plasurf.api.auth.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import tools.jackson.databind.annotation.JsonDeserialize;

/** 근거: plasurf-docs design/api/openapi/member/components.yaml EmailVerificationRequest. 코드와 UUID를 좁게 받는 이유는 SignupEmailVerificationRequest에 있다. */
public record WithdrawalRequest(
        @NotNull @JsonDeserialize(using = SignupEmailVerificationRequest.CanonicalUuidOnly.class) UUID challengeId,
        @NotNull @Pattern(regexp = "[0-9]{6}") @JsonDeserialize(using = SignupEmailVerificationRequest.StringTokenOnly.class) String code) {

    /** 기본 toString은 코드를 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "WithdrawalRequest[challengeId=" + challengeId + ", code=<hidden>]";
    }
}
