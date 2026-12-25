package com.plasurf.api.auth.dto;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.json.JsonBody;
import java.nio.charset.StandardCharsets;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 근거: plasurf-docs design/api/openapi/member/authentication.yaml OAuthStartRequest, design/api/authentication.md "콜백 처리 규칙"
 * 형식(parse)과 경로 규칙(validatedReturnPath)을 나눈 이유: 그 사이에 Origin을 확인한다.
 */
public record OAuthStartRequest(String returnPath) {

    private static final int MAX_LENGTH = 2048;

    /**
     * @param body 본문이 비어 있으면 null
     * @throws ApiException 400 VALIDATION_FAILED: 객체가 아니거나 returnPath가 문자열이 아니다(null 포함)
     */
    public static OAuthStartRequest parse(JsonMapper mapper, byte[] body) {
        if (body == null) {
            return new OAuthStartRequest(null);
        }
        JsonNode node = JsonBody.object(JsonBody.read(mapper, body));
        return new OAuthStartRequest(node.has("returnPath") ? JsonBody.string(node.get("returnPath")) : null);
    }

    /**
     * 다른 사이트로 보내는 데 쓰이지 않게 내부 경로만 받는다. 짝 없는 서로게이트는 저장할 수 없어 거절한다.
     *
     * @return 보내지 않았으면 null
     */
    public String validatedReturnPath() {
        if (returnPath != null && !isInternalPath(returnPath)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return returnPath;
    }

    private static boolean isInternalPath(String path) {
        return path.startsWith("/")
                && !path.startsWith("//")
                && path.indexOf('\\') < 0
                && path.codePoints().noneMatch(Character::isISOControl)
                && path.codePointCount(0, path.length()) <= MAX_LENGTH
                && StandardCharsets.UTF_8.newEncoder().canEncode(path);
    }

    @Override
    public String toString() {
        return "OAuthStartRequest[returnPath=<hidden>]";
    }
}
