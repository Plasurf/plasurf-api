package com.plasurf.api.auth.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;

/**
 * 근거: plasurf-docs design/api/openapi/member/components.yaml EmailVerificationRequest (challengeId uuid, code ^[0-9]{6}$)
 * code는 앞자리 0을 지키려고 문자열로 받는다. [0-9]로 쓰는 이유: 다른 문자 체계의 숫자(예: 아랍 숫자)를 받지 않는다.
 */
public record SignupEmailVerificationRequest(@NotNull UUID challengeId, @NotNull @Pattern(regexp = "[0-9]{6}") String code) {

    /** 기본 toString은 코드를 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "SignupEmailVerificationRequest[challengeId=" + challengeId + ", code=<hidden>]";
    }
}
