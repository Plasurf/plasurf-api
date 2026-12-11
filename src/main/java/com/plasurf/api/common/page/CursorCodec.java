package com.plasurf.api.common.page;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

/**
 * 목록 API의 불투명 커서를 만들고 읽는다.
 * 근거: plasurf-docs design/api/README.md "페이지 조회", design/api/openapi/common.yaml Cursor, InvalidPage
 *
 * 커서 = base64url(패딩 없음)로 감싼 JSON { v: 형식 버전, r: 경로 구분값, c: 조회 조건, p: 접근 주체, k: 마지막 항목의 정렬 키 }.
 * 다섯 필드는 모두 있어야 한다. p는 비로그인 목록이면 null이지만 필드 자체가 없으면 잘못된 커서다(PR #51 리뷰).
 * 정렬 키는 목록마다 다른 record로 둔다(예: 생성 시각과 id). 키의 필드가 빠졌거나 null이면 잘못된 커서다.
 * 키 값의 범위(예: DB에 넘길 수 있는 시각)는 키 record의 생성자가 검사하고(CursorKeys), 생성자가 던지면 잘못된 커서다.
 *
 * 서명하지 않는 이유: 커서를 조작해도 자기 데이터 밖을 읽을 수 없다.
 *   - 서버가 페이지마다 현재 열람 권한을 다시 적용한다(문서). 커서는 "어디부터"만 정하고 "무엇을 볼 수 있나"는 정하지 않는다.
 *   - 커서의 접근 주체를 현재 토큰의 프로필과 대조하므로, 다른 사람의 커서를 가져와도 400이다.
 *   - 정렬 키를 바꿔 봐야 자기 목록의 다른 위치로 건너뛸 뿐이다.
 *   서명을 버리면서 키 관리와 교체 부담도 없앴다. 정렬 키에 남에게 보이면 안 되는 값을 넣는 목록이 생기면 이 판단을 다시 한다.
 *
 * 앱의 HTTP JSON 설정(Spring의 JsonMapper 빈)을 쓰지 않고 따로 둔다. 응답 형식 설정이 바뀌어도 커서 형식이 따라 바뀌지 않게 하고,
 * 빠진 필드를 엄격하게 거절하려는 것이다.
 *
 * 주의: 커서 원문은 로그와 예외 메시지에 넣지 않는다. 조회 조건(검색어 등)이 들어 있다. 그래서 파싱 예외도 원인으로 잇지 않는다.
 */
@Component
public class CursorCodec {

    /** 커서 형식을 바꾸면 올린다. 옛 커서는 400 INVALID_CURSOR가 되고 웹은 첫 페이지부터 다시 읽는다(문서). */
    static final int VERSION = 1;

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    /** 봉투의 required 필드가 빠지면 실패시킨다. null은 허용해(p) 값 검사는 isIssuedFor가 한다. */
    private static final ObjectReader ENVELOPE = MAPPER.readerFor(Envelope.class)
            .with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);
    /** 키 record의 필드가 빠졌거나 null이면 실패시킨다. 봉투의 p(접근 주체)는 null일 수 있어 키에만 적용한다. */
    private static final ObjectReader KEY = MAPPER.reader()
            .with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES, DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES);

    /** @param lastKey 이 페이지 마지막 항목의 정렬 키. 다음 페이지는 이 키 다음부터다 */
    public String encode(CursorScope scope, Object lastKey) {
        Envelope envelope = new Envelope(VERSION, scope.route(), scope.conditions(), scope.viewer(), MAPPER.valueToTree(lastKey));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(MAPPER.writeValueAsBytes(envelope));
    }

    /**
     * @param cursor 쿼리의 cursor 원문. 없으면(null) 첫 페이지라 빈 값
     * @return 이전 페이지 마지막 항목의 정렬 키
     * @throws ApiException 400 INVALID_CURSOR: 형식이 잘못됐거나(키 생성자가 거절한 값 포함) 다른 경로, 조회 조건, 접근 주체에 발급된 커서
     */
    public <K> Optional<K> decode(String cursor, CursorScope scope, Class<K> keyType) {
        if (cursor == null) {
            return Optional.empty();
        }
        Envelope envelope = readEnvelope(cursor);
        if (!envelope.isIssuedFor(scope)) {
            throw invalid();
        }
        try {
            K key = KEY.forType(keyType).readValue(envelope.key());
            if (key == null) {
                throw invalid();
            }
            return Optional.of(key);
        } catch (IllegalArgumentException | JacksonException e) {
            // Jackson은 생성자 예외를 ValueInstantiationException(JacksonException)으로 감싼다. 감싸지 않는 경우도 같이 받는다.
            throw invalid();
        }
    }

    private static Envelope readEnvelope(String cursor) {
        try {
            Envelope envelope = ENVELOPE.readValue(Base64.getUrlDecoder().decode(cursor));
            if (envelope == null) {
                throw invalid();
            }
            return envelope;
        } catch (IllegalArgumentException | JacksonException e) {
            throw invalid();
        }
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.INVALID_CURSOR);
    }

    /** 커서 안의 JSON. 커서를 짧게 하려고 이름을 한 글자로 쓴다. */
    record Envelope(
            @JsonProperty(value = "v", required = true) int version,
            @JsonProperty(value = "r", required = true) String route,
            @JsonProperty(value = "c", required = true) Map<String, String> conditions,
            @JsonProperty(value = "p", required = true) UUID viewer,
            @JsonProperty(value = "k", required = true) JsonNode key) {

        boolean isIssuedFor(CursorScope scope) {
            return version == VERSION
                    && key != null && key.isObject()
                    && scope.route().equals(route)
                    && scope.conditions().equals(conditions)
                    && Objects.equals(scope.viewer(), viewer);
        }
    }
}
