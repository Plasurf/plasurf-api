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

    /** PR #51 3차 리뷰: Map.of로는 순서가 다른 입력을 보장하지 못해, 커서 JSON에서 c의 필드 순서만 바꾼다. */
    @Test
    @DisplayName("커서 안 조회 조건 c의 필드 순서가 달라도 같은 조건으로 보고 같은 키를 돌려준다")
    void conditionsIgnoreOrder() {
        String key = ",\"p\":\"" + VIEWER + "\",\"k\":{\"createdAt\":\"2026-12-11T03:00:00.123456Z\",\"id\":\"" + KEY.id() + "\"}}";
        String qFirst = wrap("{\"v\":1,\"r\":\"GET /things\",\"c\":{\"q\":\"카페\",\"sort\":\"recent\"}" + key);
        String sortFirst = wrap("{\"v\":1,\"r\":\"GET /things\",\"c\":{\"sort\":\"recent\",\"q\":\"카페\"}" + key);

        assertThat(codec.decode(qFirst, SCOPE, Key.class)).contains(KEY);
        assertThat(codec.decode(sortFirst, SCOPE, Key.class)).contains(KEY);
    }

    /** PR #51 3차 리뷰: 같은 필드가 두 번 나오면 뒤의 값이 앞을 덮어 통과했다. */
    @Test
    @DisplayName("봉투, 조회 조건, 정렬 키에 같은 필드가 두 번 나오면 뒤의 값이 맞아도 400 INVALID_CURSOR")
    void rejectsDuplicateFields() {
        String c = "\"c\":{\"q\":\"카페\",\"sort\":\"recent\"}";
        String p = "\"p\":\"" + VIEWER + "\"";
        String k = "\"k\":{\"createdAt\":\"2026-12-11T03:00:00Z\",\"id\":\"" + KEY.id() + "\"}";

        assertThat(codec.decode(wrap("{\"v\":1,\"r\":\"GET /things\"," + c + "," + p + "," + k + "}"), SCOPE, Key.class)).isPresent();
        assertInvalid(() -> codec.decode(wrap("{\"v\":2,\"v\":1,\"r\":\"GET /things\"," + c + "," + p + "," + k + "}"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(wrap("{\"v\":1,\"r\":\"GET /things\",\"c\":{\"q\":\"식당\",\"q\":\"카페\",\"sort\":\"recent\"},"
                + p + "," + k + "}"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(wrap("{\"v\":1,\"r\":\"GET /things\"," + c + "," + p + ",\"k\":{\"createdAt\":\"2026-12-11T03:00:00Z\","
                + "\"id\":\"" + UUID.randomUUID() + "\",\"id\":\"" + KEY.id() + "\"}}"), SCOPE, Key.class));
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

    /** PR #51 2차 리뷰: Jackson 기본 설정이 v: 1.5를 1로 바꿔 통과시켰다. */
    @Test
    @DisplayName("형식 버전 v는 정수 1만 받는다. 1.5, 1.0, \"1\", true는 400 INVALID_CURSOR")
    void rejectsCoercedVersion() {
        String rest = ",\"r\":\"GET /things\",\"c\":{\"q\":\"카페\",\"sort\":\"recent\"},\"p\":\"" + VIEWER
                + "\",\"k\":{\"createdAt\":\"2026-12-11T03:00:00Z\",\"id\":\"" + KEY.id() + "\"}}";

        assertThat(codec.decode(wrap("{\"v\":1" + rest), SCOPE, Key.class)).isPresent();
        for (String version : new String[] {"1.5", "1.0", "\"1\"", "true"}) {
            assertInvalid(() -> codec.decode(wrap("{\"v\":" + version + rest), SCOPE, Key.class));
        }
    }

    @Test
    @DisplayName("조회 조건 c의 값이 문자열이 아니면(숫자, 불리언) 같은 문자열 조건이어도 400 INVALID_CURSOR")
    void rejectsCoercedConditionValue() {
        CursorScope scope = new CursorScope("GET /things", Map.of("page", "1", "open", "true"), VIEWER);
        String key = ",\"p\":\"" + VIEWER + "\",\"k\":{\"createdAt\":\"2026-12-11T03:00:00Z\",\"id\":\"" + KEY.id() + "\"}}";

        assertThat(codec.decode(wrap("{\"v\":1,\"r\":\"GET /things\",\"c\":{\"page\":\"1\",\"open\":\"true\"}" + key), scope, Key.class))
                .isPresent();
        assertInvalid(() -> codec.decode(wrap("{\"v\":1,\"r\":\"GET /things\",\"c\":{\"page\":1,\"open\":\"true\"}" + key), scope, Key.class));
        assertInvalid(() -> codec.decode(wrap("{\"v\":1,\"r\":\"GET /things\",\"c\":{\"page\":\"1\",\"open\":true}" + key), scope, Key.class));
    }

    @Test
    @DisplayName("정렬 키는 서버가 만든 모양(시각 문자열, UUID 문자열)만 받는다. id가 숫자이거나 시각이 epoch 숫자, 대문자 UUID면 400 INVALID_CURSOR")
    void rejectsKeyInOtherShape() {
        String time = "\"createdAt\":\"2026-12-11T03:00:00Z\"";
        String id = "\"id\":\"" + KEY.id() + "\"";

        assertThat(codec.decode(envelope(1, "{" + time + "," + id + "}"), SCOPE, Key.class)).isPresent();
        assertInvalid(() -> codec.decode(envelope(1, "{" + time + ",\"id\":12345}"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(envelope(1, "{\"createdAt\":1765422000," + id + "}"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(envelope(1, "{\"createdAt\":1765422000.5," + id + "}"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(envelope(1, "{" + time + ",\"id\":\"" + KEY.id().toString().toUpperCase() + "\"}"), SCOPE, Key.class));
    }

    @Test
    @DisplayName("형식 버전이 다르면 400 INVALID_CURSOR")
    void rejectsOtherVersion() {
        String key = "{\"createdAt\":\"2026-12-11T03:00:00Z\",\"id\":\"" + KEY.id() + "\"}";

        assertThat(codec.decode(envelope(CursorCodec.VERSION, key), SCOPE, Key.class)).isPresent();
        assertInvalid(() -> codec.decode(envelope(CursorCodec.VERSION + 1, key), SCOPE, Key.class));
    }

    /** PR #51 리뷰: p를 빼도 명시적 null과 같게 읽혀 통과했다. */
    @Test
    @DisplayName("접근 주체 p는 null이면 비로그인 목록으로 받고, 필드가 아예 없으면 400 INVALID_CURSOR")
    void requiresViewerField() {
        CursorScope anonymous = new CursorScope("GET /things", Map.of(), null);
        String key = "{\"createdAt\":\"2026-12-11T03:00:00Z\",\"id\":\"" + KEY.id() + "\"}";

        assertThat(codec.decode(wrap("{\"v\":1,\"r\":\"GET /things\",\"c\":{},\"p\":null,\"k\":" + key + "}"), anonymous, Key.class))
                .isPresent();
        assertInvalid(() -> codec.decode(wrap("{\"v\":1,\"r\":\"GET /things\",\"c\":{},\"k\":" + key + "}"), anonymous, Key.class));
    }

    @Test
    @DisplayName("봉투의 v, r, c, k 중 하나라도 없으면 400 INVALID_CURSOR")
    void requiresEveryEnvelopeField() {
        String key = "\"k\":{\"createdAt\":\"2026-12-11T03:00:00Z\",\"id\":\"" + KEY.id() + "\"}";
        String scope = "\"c\":{\"q\":\"카페\",\"sort\":\"recent\"},\"p\":\"" + VIEWER + "\"";

        assertInvalid(() -> codec.decode(wrap("{\"r\":\"GET /things\"," + scope + "," + key + "}"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(wrap("{\"v\":1," + scope + "," + key + "}"), SCOPE, Key.class));
        assertInvalid(() -> codec.decode(wrap("{\"v\":1,\"r\":\"GET /things\",\"p\":\"" + VIEWER + "\"," + key + "}"),
                new CursorScope("GET /things", Map.of(), VIEWER), Key.class));
        assertInvalid(() -> codec.decode(wrap("{\"v\":1,\"r\":\"GET /things\"," + scope + "}"), SCOPE, Key.class));
    }

    record CheckedKey(Instant createdAt, UUID id) {
        CheckedKey {
            CursorKeys.requireStorable(createdAt);
        }
    }

    /** PR #51 리뷰: Instant로는 읽히지만 DB에 넘길 수 없는 시각이 500이 됐다. 키 생성자가 거절하면 잘못된 커서다. */
    @Test
    @DisplayName("키 생성자가 거절한 값(범위 밖 시각)은 400 INVALID_CURSOR, 범위 끝은 받는다")
    void rejectsKeyRefusedByConstructor() {
        CursorScope scope = new CursorScope("GET /things", Map.of(), null);
        String id = "\"id\":\"" + KEY.id() + "\"";

        for (String time : new String[] {"+1000000000-12-31T23:59:59.999999999Z", "+300000-01-01T00:00:00Z", "+10000-01-01T00:00:00Z",
                "0000-12-31T23:59:59.999999999Z", "-5000-01-01T00:00:00Z"}) {
            String cursor = wrap("{\"v\":1,\"r\":\"GET /things\",\"c\":{},\"p\":null,\"k\":{\"createdAt\":\"" + time + "\"," + id + "}}");
            assertInvalid(() -> codec.decode(cursor, scope, CheckedKey.class));
        }
        assertThat(codec.decode(codec.encode(scope, new Key(CursorKeys.MIN_TIME, KEY.id())), scope, CheckedKey.class)).isPresent();
        assertThat(codec.decode(codec.encode(scope, new Key(CursorKeys.MAX_TIME, KEY.id())), scope, CheckedKey.class)).isPresent();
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
