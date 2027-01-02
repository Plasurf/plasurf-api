package com.plasurf.api.common.json;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 바이트로 받은 JSON 본문을 트리로 읽고 필드 값을 꺼낸다. 값이 맞지 않으면 모두 400 VALIDATION_FAILED다.
 * 근거: plasurf-docs design/api/README.md "오류와 재시도"(필수 값이 빠졌거나 값의 타입이 틀리면 400 VALIDATION_FAILED)
 *
 * 레코드 바인딩 대신 쓰는 이유: "보내지 않음"과 null을 나눠야 하고, null을 받지 않는 필드와 정하지 않은 필드를 400으로 거절해야 한다.
 * Jackson 바인딩은 둘 다 null로 만들어 구분할 수 없다. 꺼내는 메서드는 없는 필드(JsonNode.get()이 주는 Java null)도 400으로
 * 거절한다. 내 장소 기록 변경에서 쓰던 규칙을 게시글 작성과 수정이 같이 쓰려고 옮겼다.
 */
public final class JsonBody {

    private JsonBody() {
    }

    /**
     * 본문이 있고 JSON 형식인지 본다. 오류는 JsonNode로 받던 때(Spring의 본문 읽기 규칙)와 같게 둔다.
     * - Content-Type 없는 빈 본문, JSON 형식의 빈 본문: 400 VALIDATION_FAILED
     * - 그 밖에 JSON 형식(application/json, application/이름+json)이 아니면: 415 UNSUPPORTED_MEDIA_TYPE. 폼 형식은 서블릿이 본문을 먼저 읽어
     *   비어 보여도 415다.
     * consumes와 필수 @RequestBody를 쓰지 않는 이유: consumes는 Content-Type 없는 빈 본문을 415로, 필수 본문은 폼 형식을 400으로 바꾼다.
     *
     * @param body 없으면 null
     * @param contentType 없으면 null
     */
    public static void require(byte[] body, String contentType) throws HttpMediaTypeNotSupportedException {
        boolean empty = body == null || body.length == 0;
        if (!(empty && contentType == null)) {
            requireJson(contentType);
        }
        if (empty) {
            throw invalid();
        }
    }

    /**
     * 본문이 없어도 되는 API에서 쓴다. 본문이나 Content-Type이 있으면 JSON 형식이어야 한다(아니면 415).
     *
     * @return 본문이 비어 있으면 true
     */
    public static boolean absent(byte[] body, String contentType) throws HttpMediaTypeNotSupportedException {
        if (contentType != null || (body != null && body.length > 0)) {
            requireJson(contentType);
        }
        return body == null || body.length == 0;
    }

    /**
     * 본문 바이트를 앱의 JSON 설정 그대로 읽되, 소수는 BigDecimal로 읽는다.
     * 이유: double로 읽으면 4.5000000000000001이 4.5로 바뀌어 0.5 단위 검사를 통과했다(PR #66 2차 리뷰). 앱 전체 설정을 바꾸지 않으려고
     * 이 본문을 읽을 때만 켠다.
     *
     * @throws ApiException 400 VALIDATION_FAILED(JSON이 아님 포함)
     */
    public static JsonNode read(JsonMapper mapper, byte[] body) {
        try {
            return mapper.readerFor(JsonNode.class).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(body);
        } catch (JacksonException | NumberFormatException e) {
            // NumberFormatException: BigDecimal로 읽을 수 없는 지수(1e-2147483648 등)는 Jackson이 JacksonException으로 감싸지 않고
            // 그대로 던졌다(2026-12-12 확인, PR #66 4차 리뷰). 숫자 형식 오류라 같은 400이다.
            throw invalid();
        }
    }

    public static JsonNode object(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw invalid();
        }
        return node;
    }

    /** 객체이고 정한 필드만 있어야 한다. */
    public static JsonNode object(JsonNode node, Set<String> allowed) {
        for (String name : object(node).propertyNames()) {
            if (!allowed.contains(name)) {
                throw invalid();
            }
        }
        return node;
    }

    public static String string(JsonNode node) {
        if (node == null || !node.isString()) {
            throw invalid();
        }
        return node.stringValue();
    }

    /** 보낸 null만 null로 읽는다. 없는 필드(Java null)는 400이다. */
    public static String nullableString(JsonNode node) {
        return node != null && node.isNull() ? null : string(node);
    }

    /** 표준 표기(8-4-4-4-12, 36자)만 받는다. UUID.fromString은 "1-1-1-1-1"처럼 짧은 표기도 받아서 길이와 왕복 결과를 함께 본다. */
    public static UUID uuid(JsonNode node) {
        String value = string(node);
        try {
            UUID id = UUID.fromString(value);
            if (value.length() != 36 || !id.toString().equalsIgnoreCase(value)) {
                throw invalid();
            }
            return id;
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    /** 순서 그대로, 서로 다른 UUID, 최대 max개. null은 받지 않는다(OpenAPI의 photoIds는 type: array). */
    public static List<UUID> uuids(JsonNode node, int max) {
        if (node == null || !node.isArray() || node.size() > max) {
            throw invalid();
        }
        List<UUID> ids = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        for (JsonNode item : node) {
            UUID id = uuid(item);
            if (!seen.add(id)) {
                throw invalid();
            }
            ids.add(id);
        }
        return List.copyOf(ids);
    }

    private static void requireJson(String contentType) throws HttpMediaTypeNotSupportedException {
        MediaType type;
        try {
            type = contentType == null ? null : MediaType.parseMediaType(contentType);
        } catch (InvalidMediaTypeException e) {
            type = null;
        }
        if (type == null || !isJson(type)) {
            throw new HttpMediaTypeNotSupportedException("JSON 본문만 받는다");
        }
    }

    /**
     * 최상위 타입이 정확히 application이고, 서브타입이 json이거나 와일드카드가 아닌 "이름+json"일 때만 JSON 본문으로 본다.
     * isCompatibleWith를 쓰지 않는 이유: 와일드카드(*\/*, application/*)도 맞다고 보고, 접미사만 보면 text/example+json도 통과했다
     * (PR #66 3차 리뷰). MediaType은 타입과 서브타입을 소문자로 바꿔 두어 대소문자는 따로 보지 않는다.
     */
    private static boolean isJson(MediaType type) {
        if (!"application".equals(type.getType()) || type.isWildcardSubtype()) {
            return false;
        }
        String subtype = type.getSubtype();
        return subtype.equals("json") || (subtype.endsWith("+json") && subtype.length() > "+json".length());
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED);
    }
}
