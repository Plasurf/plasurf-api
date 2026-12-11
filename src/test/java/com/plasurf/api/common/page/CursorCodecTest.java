package com.plasurf.api.common.page;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.error.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기준: plasurf-docs design/api/README.md "페이지 조회"
 * (불투명 커서, 형식이 잘못됐거나 다른 경로, 조회 조건, 접근 주체에 발급된 커서는 400 INVALID_CURSOR)
 */
@DisplayName("커서")
class CursorCodecTest {

    record Key(Instant createdAt, UUID id) {
    }

    private static final UUID VIEWER = UUID.fromString("0190a8a0-0000-7000-8000-000000000001");
    /** DB(timestamptz)는 마이크로초까지 갖는다. 커서를 거쳐도 그대로여야 같은 시각 경계에서 빠지거나 겹치지 않는다. */
    private static final Key KEY = new Key(Instant.parse("2026-12-11T03:00:00.123456Z"), UUID.fromString("0190a8a0-0000-7000-8000-0000000000ff"));
    private static final CursorScope SCOPE = new CursorScope("GET /things", Map.of("q", "카페", "sort", "recent"), VIEWER);

    private final CursorCodec codec = new CursorCodec();

    @Test
    @DisplayName("같은 범위면 넣은 정렬 키를 그대로 돌려준다. 커서는 base64url 문자만 쓴다")
    void roundTrips() {
        String cursor = codec.encode(SCOPE, KEY);

        assertThat(cursor).matches("[A-Za-z0-9_-]+");
        assertThat(codec.decode(cursor, SCOPE, Key.class)).contains(KEY);
        assertThat(codec.decode(cursor, SCOPE, Key.class)).as("두 번 읽어도 같다").contains(KEY);
    }

    @Test
    @DisplayName("커서가 없으면 첫 페이지라 빈 값이다")
    void absentCursorIsFirstPage() {
        assertThat(codec.decode(null, SCOPE, Key.class)).isEmpty();
    }

    @Test
    @DisplayName("조회 조건은 넣은 순서와 관계없이 같은 조건으로 본다")
    void conditionsIgnoreOrder() {
        String cursor = codec.encode(SCOPE, KEY);
        CursorScope reordered = new CursorScope("GET /things", new java.util.LinkedHashMap<>(Map.of("sort", "recent", "q", "카페")), VIEWER);

        assertThat(codec.decode(cursor, reordered, Key.class)).contains(KEY);
    }

    @Test
    @DisplayName("로그인 없이 쓰는 목록(접근 주체 null)도 만들고 읽는다. 로그인한 주체의 요청에는 쓸 수 없다")
    void anonymousViewer() {
        CursorScope anonymous = new CursorScope("GET /things", Map.of(), null);
        String cursor = codec.encode(anonymous, KEY);

        assertThat(codec.decode(cursor, anonymous, Key.class)).contains(KEY);
        assertInvalid(() -> codec.decode(cursor, new CursorScope("GET /things", Map.of(), VIEWER), Key.class));
    }

    @Test
    @DisplayName("다른 경로, 다른 조회 조건, 다른 접근 주체에 발급된 커서는 400 INVALID_CURSOR")
    void rejectsOtherScope() {
        String cursor = codec.encode(SCOPE, KEY);

        assertInvalid(() -> codec.decode(cursor, new CursorScope("GET /others", SCOPE.conditions(), VIEWER), Key.class));
        assertInvalid(() -> codec.decode(cursor, new CursorScope("GET /things", Map.of("q", "식당", "sort", "recent"), VIEWER), Key.class));
        assertInvalid(() -> codec.decode(cursor, new CursorScope("GET /things", Map.of("q", "카페"), VIEWER), Key.class));
        assertInvalid(() -> codec.decode(cursor, new CursorScope("GET /things", SCOPE.conditions(), UUID.randomUUID()), Key.class));
    }

    @Test
    @DisplayName("base64url이 아니거나, JSON이 아니거나, 빈 문자열이면 400 INVALID_CURSOR")
    void rejectsMalformed() {
        assertInvalid(() -> codec.decode("", SCOPE, Key.class));
        assertInvalid(() -> codec.decode("!!!", SCOPE, Key.class));
        assertInvalid(() -> codec.decode("a+b/", SCOPE, Key.class));
        assertInvalid(() -> codec.decode(wrap("hello"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(wrap("null"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(wrap("[]"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(codec.encode(SCOPE, KEY) + "AAAA", SCOPE, Key.class));
    }

    @Test
    @DisplayName("정렬 키의 필드가 빠졌거나 null이거나 타입이 틀리거나 모르는 필드가 있으면 400 INVALID_CURSOR")
    void rejectsBrokenKey() {
        assertInvalid(() -> codec.decode(envelope(1, "{\"id\":\"" + KEY.id() + "\"}"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(envelope(1, "{\"createdAt\":null,\"id\":\"" + KEY.id() + "\"}"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(envelope(1, "{\"createdAt\":\"어제\",\"id\":\"" + KEY.id() + "\"}"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(envelope(1, "{\"createdAt\":\"2026-12-11T03:00:00Z\",\"id\":\"" + KEY.id() + "\",\"x\":1}"),
                SCOPE, Key.class));
        assertInvalid(() -> codec.decode(envelope(1, "null"), SCOPE, Key.class));
    }

    @Test
    @DisplayName("형식 버전이 다르면 400 INVALID_CURSOR")
    void rejectsOtherVersion() {
        String key = "{\"createdAt\":\"2026-12-11T03:00:00Z\",\"id\":\"" + KEY.id() + "\"}";

        assertThat(codec.decode(envelope(CursorCodec.VERSION, key), SCOPE, Key.class)).isPresent();
        assertInvalid(() -> codec.decode(envelope(CursorCodec.VERSION + 1, key), SCOPE, Key.class));
    }

    private static String envelope(int version, String keyJson) {
        return wrap("{\"v\":" + version + ",\"r\":\"GET /things\",\"c\":{\"q\":\"카페\",\"sort\":\"recent\"},\"p\":\"" + VIEWER + "\",\"k\":" + keyJson + "}");
    }

    private static String wrap(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertInvalid(ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo("INVALID_CURSOR");
                    assertThat(e.status().value()).isEqualTo(400);
                    assertThat(e.getCause()).as("파싱 예외 메시지에 커서 내용이 들어갈 수 있어 잇지 않는다").isNull();
                });
    }
}
