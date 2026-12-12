package com.plasurf.api.common.json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 기준: plasurf-docs design/api/README.md "오류와 재시도"(값의 타입이 틀리면 400 VALIDATION_FAILED), openapi의 photoIds(uuid, maxItems, uniqueItems).
 * HTTP 테스트만으로는 부족하다: 형식 검사를 지워도 없는 이미지라 같은 400이 나와 잡지 못했다(2026-12-12 회귀 확인).
 * Content-Type과 숫자 읽기는 MyPlaceRecordPatchControllerTest가 HTTP로 확인한다.
 */
@DisplayName("JSON 본문 읽기")
class JsonBodyTest {

    private static final String A = "0190d4a2-0000-7000-8000-00000000000a";
    private static final String B = "0190d4a2-0000-7000-8000-00000000000b";

    private static JsonNode read(String json) {
        return JsonBody.read(JsonMapper.builder().build(), json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("UUID 목록은 순서대로, 최대 개수까지 읽는다")
    void readsUuids() {
        assertThat(JsonBody.uuids(read("[\"" + B + "\",\"" + A.toUpperCase() + "\"]"), 2)).containsExactly(UUID.fromString(B), UUID.fromString(A));
        assertThat(JsonBody.uuids(read("[]"), 2)).isEmpty();
    }

    @Test
    @DisplayName("최대 개수를 넘거나, 중복이거나, 표준 표기가 아니거나, 배열이 아니면 400 VALIDATION_FAILED다")
    void rejectsUuids() {
        for (String json : List.of("[\"" + A + "\",\"" + B + "\"]", "[\"" + A + "\",\"" + A + "\"]", "[\"1-1-1-1-1\"]", "[\"xyz\"]", "[1]", "[null]",
                "null", "\"" + A + "\"")) {
            int max = json.contains(B) ? 1 : 2;
            assertThatThrownBy(() -> JsonBody.uuids(read(json), max)).as(json).isInstanceOfSatisfying(ApiException.class,
                    e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED.name()));
        }
    }

    /** 가설: 없는 필드를 JsonNode.get()으로 꺼내면 Java null이라, 막지 않으면 400이 아니라 NullPointerException(500)이 난다(PR #71 리뷰). */
    @ParameterizedTest(name = "{0}")
    @MethodSource("readers")
    @DisplayName("없는 필드를 꺼내 넘기면 NullPointerException이 아니라 400 VALIDATION_FAILED다")
    void rejectsMissingField(String name, Consumer<JsonNode> reader) {
        JsonNode missing = read("{}").get("field");

        assertThatThrownBy(() -> reader.accept(missing)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED.name()));
    }

    static Stream<Arguments> readers() {
        return Stream.of(reader("object", JsonBody::object), reader("object(정한 필드만)", node -> JsonBody.object(node, Set.of("field"))),
                reader("string", JsonBody::string), reader("nullableString", JsonBody::nullableString), reader("uuid", JsonBody::uuid),
                reader("uuids", node -> JsonBody.uuids(node, 1)));
    }

    private static Arguments reader(String name, Consumer<JsonNode> reader) {
        return Arguments.of(name, reader);
    }

    @Test
    @DisplayName("보낸 null은 없는 필드와 다르다. nullableString은 null로 읽고 string은 400이다")
    void readsExplicitNull() {
        JsonNode sent = read("{\"field\":null}").get("field");

        assertThat(JsonBody.nullableString(sent)).isNull();
        assertThatThrownBy(() -> JsonBody.string(sent)).isInstanceOf(ApiException.class);
    }
}
