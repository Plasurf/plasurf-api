package com.plasurf.api.common.json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
}
