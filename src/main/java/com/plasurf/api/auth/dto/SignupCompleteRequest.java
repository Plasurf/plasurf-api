package com.plasurf.api.auth.dto;

import com.plasurf.api.auth.dto.SignupEmailVerificationRequest.StringTokenOnly;
import com.plasurf.api.auth.entity.ConsentDocumentVersion;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 근거: plasurf-docs design/api/openapi/member/signup.yaml SignupCompleteRequest
 * password는 선택이다. 이메일 가입에는 있어야 하고 소셜 가입에는 없어야 하는데, 가입 방식은 세션을 읽어야 알 수 있어
 * SignupCompletionService가 확인한다. JSON null은 값이 없는 것과 같다.
 * 문자열이 아닌 값(숫자 등)은 StringTokenOnly가 400 VALIDATION_FAILED로 막는다.
 */
public record SignupCompleteRequest(
        @NotNull @JsonDeserialize(using = StringTokenOnly.class) String username,
        @JsonDeserialize(using = StringTokenOnly.class) String nickname,
        @JsonDeserialize(using = StringTokenOnly.class) String password,
        @NotNull List<@NotNull @Valid Consent> consents) {

    public record Consent(
            @NotNull @JsonDeserialize(using = StringTokenOnly.class) String code,
            @NotNull @JsonDeserialize(using = StringTokenOnly.class) String version) {
    }

    /** 제출한 동의를 문서 버전 키로. 같은 항목을 여러 번 보내도 하나로 본다. */
    public Set<ConsentDocumentVersion.Key> consentKeys() {
        return consents.stream().map(c -> new ConsentDocumentVersion.Key(c.code(), c.version())).collect(Collectors.toSet());
    }

    /** 기본 toString은 사용자명, 닉네임, 비밀번호를 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "SignupCompleteRequest[username=<hidden>, nickname=<hidden>, password=<hidden>, consents=" + consents + "]";
    }
}
