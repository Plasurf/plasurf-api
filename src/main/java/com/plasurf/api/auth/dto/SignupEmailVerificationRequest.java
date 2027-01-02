package com.plasurf.api.auth.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 근거: plasurf-docs design/api/openapi/member/components.yaml EmailVerificationRequest (challengeId uuid, code string ^[0-9]{6}$)
 * code는 앞자리 0을 지키려고 문자열로 받는다. [0-9]로 쓰는 이유: 다른 문자 체계의 숫자(예: 아랍 숫자)를 받지 않는다.
 */
public record SignupEmailVerificationRequest(
        @NotNull @JsonDeserialize(using = CanonicalUuidOnly.class) UUID challengeId,
        @NotNull @Pattern(regexp = "[0-9]{6}") @JsonDeserialize(using = StringTokenOnly.class) String code) {

    /** 기본 toString은 코드를 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "SignupEmailVerificationRequest[challengeId=" + challengeId + ", code=<hidden>]";
    }

    /**
     * JSON 문자열만 받는다. 숫자를 넣으면 공통 400 VALIDATION_FAILED로 나간다(HttpMessageNotReadableException).
     * 이유: Jackson 기본값은 숫자 123456을 문자열 "123456"으로 바꿔 받아 계약(type: string)과 다른 요청이 확인까지 통과했다(PR #25 리뷰).
     *   012345 같은 코드를 숫자로 보내면 앞자리 0이 사라진다. 공통 Jackson 설정은 다른 API에 영향이 있어 이 필드만 막는다.
     */
    static class StringTokenOnly extends ValueDeserializer<String> {

        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return (String) context.handleUnexpectedToken(String.class, parser);
            }
            return parser.getString();
        }
    }

    /**
     * 36자 하이픈 UUID 문자열(대소문자 16진수)만 받는다. 그 밖에는 공통 400 VALIDATION_FAILED로 나간다.
     * 이유: Jackson 3 UUIDDeserializer는 24자 Base64, 22자 URL용 Base64도 UUID로 풀어 받아,
     *   계약(format: uuid)과 다른 요청이 확인까지 통과했다(PR #25 리뷰). 공통 Jackson 설정은 다른 API에 영향이 있어 이 필드만 막는다.
     */
    static class CanonicalUuidOnly extends ValueDeserializer<UUID> {

        private static final java.util.regex.Pattern CANONICAL =
                java.util.regex.Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

        @Override
        public UUID deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING) || !CANONICAL.matcher(parser.getString()).matches()) {
                return (UUID) context.handleUnexpectedToken(UUID.class, parser);
            }
            return UUID.fromString(parser.getString());
        }
    }
}
