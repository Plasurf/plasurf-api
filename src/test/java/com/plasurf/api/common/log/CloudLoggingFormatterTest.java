package com.plasurf.api.common.log;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 기준: plasurf-docs infrastructure/operations.md "로그". 필드 이름과 심각도 값은 Cloud Logging LogEntry,
 * stack_trace는 Error Reporting 오류 형식을 따른다.
 */
@DisplayName("구조화 로그 형식")
class CloudLoggingFormatterTest {

    private static final String TRACE_FIELD = "logging.googleapis.com/trace";

    private final CloudLoggingFormatter formatter = new CloudLoggingFormatter();
    private final JsonMapper json = JsonMapper.builder().build();
    private final LoggerContext context = new LoggerContext();

    @Test
    @DisplayName("정한 필드만 싣고 값이 그대로다")
    void writesOnlyDefinedFields() {
        LoggingEvent event = event(Level.INFO, "저장 {}건", null,
                Map.of("requestId", "req_1", "traceId", "0af7651916cd43dd8448eb211c80319c"), 3);

        JsonNode line = parse(formatter.format(event));

        assertThat(line.propertyNames()).containsExactly(
                "time", "severity", "message", "logger", "thread", "requestId", TRACE_FIELD);
        assertThat(line.get("time").asString()).isEqualTo("2026-01-02T03:04:05.123456Z");
        assertThat(line.get("severity").asString()).isEqualTo("INFO");
        assertThat(line.get("message").asString()).isEqualTo("저장 3건");
        assertThat(line.get("logger").asString()).isEqualTo("com.plasurf.test");
        assertThat(line.get("thread").asString()).isEqualTo("worker-1");
        assertThat(line.get("requestId").asString()).isEqualTo("req_1");
        assertThat(line.get(TRACE_FIELD).asString()).isEqualTo("0af7651916cd43dd8448eb211c80319c");
    }

    @ParameterizedTest
    @CsvSource({"ERROR,ERROR", "WARN,WARNING", "INFO,INFO", "DEBUG,DEBUG", "TRACE,DEBUG"})
    @DisplayName("심각도는 Cloud Logging이 읽는 이름이다")
    void mapsSeverity(String level, String severity) {
        LoggingEvent event = event(Level.toLevel(level), "x", null, Map.of());

        JsonNode line = parse(formatter.format(event));

        assertThat(line.get("severity").asString()).isEqualTo(severity);
    }

    @Test
    @DisplayName("요청 밖이고 예외가 없으면 requestId, 추적 ID, stack_trace 필드가 없다")
    void omitsAbsentFields() {
        LoggingEvent event = event(Level.INFO, "시작", null, Map.of());

        JsonNode line = parse(formatter.format(event));

        assertThat(line.propertyNames()).containsExactly("time", "severity", "message", "logger", "thread");
    }

    @Test
    @DisplayName("MDC의 다른 값은 싣지 않는다")
    void ignoresOtherMdcValues() {
        LoggingEvent event = event(Level.INFO, "x", null, Map.of("requestId", "req_1", "email", "a@b.test"));

        String output = formatter.format(event);

        assertThat(output).doesNotContain("email", "a@b.test");
    }

    @Test
    @DisplayName("줄바꿈과 따옴표가 있어도 한 줄의 올바른 JSON이다")
    void keepsOneLine() {
        String message = "첫 줄\n{\"severity\":\"ERROR\"}\r\n끝 \\ \" \t";
        LoggingEvent event = event(Level.INFO, message, null, Map.of());

        String output = formatter.format(event);

        assertOneLine(output);
        assertThat(parse(output).get("message").asString()).isEqualTo(message);
        assertThat(parse(output).get("severity").asString()).isEqualTo("INFO");
    }

    @Test
    @DisplayName("예외 스택은 원인까지 한 줄의 stack_trace에 싣는다")
    void writesStackTrace() {
        Exception error = new IllegalStateException("겉", new IllegalArgumentException("속"));
        LoggingEvent event = event(Level.ERROR, "실패", error, Map.of());

        String output = formatter.format(event);

        assertOneLine(output);
        assertThat(parse(output).get("stack_trace").asString())
                .startsWith("java.lang.IllegalStateException: 겉")
                .contains("\tat " + getClass().getName())
                .contains("Caused by: java.lang.IllegalArgumentException: 속");
    }

    @Test
    @DisplayName("스택이 상한을 넘으면 40,000자에서 자르고 JSON은 깨지지 않는다")
    void truncatesStackTrace() {
        Exception error = new IllegalStateException("\"\n\\".repeat(50_000));
        LoggingEvent event = event(Level.ERROR, "실패", error, Map.of());

        String output = formatter.format(event);

        assertOneLine(output);
        assertThat(parse(output).get("stack_trace").asString()).hasSize(40_000);
    }

    @Test
    @DisplayName("상한이 이모지 가운데면 그 글자를 빼고 자른다")
    void doesNotSplitSurrogatePair() {
        String prefix = "java.lang.IllegalStateException: ";
        String padding = "a".repeat(40_000 - prefix.length() - 1);
        Exception error = new IllegalStateException(padding + "😀".repeat(10));
        LoggingEvent event = event(Level.ERROR, "실패", error, Map.of());

        String stackTrace = parse(formatter.format(event)).get("stack_trace").asString();

        assertThat(stackTrace).hasSize(39_999).endsWith("a");
    }

    @Test
    @DisplayName("문장과 스택이 모두 한글로 길어도 한 건이 Cloud Logging의 상한 256KiB를 넘지 않는다")
    void fitsEntryLimit() {
        String korean = "가".repeat(200_000);
        LoggingEvent event = event(Level.ERROR, korean, new IllegalStateException(korean),
                Map.of("requestId", "req_1", "traceId", "0af7651916cd43dd8448eb211c80319c"));

        String output = formatter.format(event);

        assertThat(output.getBytes(StandardCharsets.UTF_8).length).isLessThan(256 * 1024);
        assertThat(parse(output).get("message").asString()).hasSize(40_000);
        assertThat(parse(output).get("requestId").asString()).isEqualTo("req_1");
    }

    private LoggingEvent event(Level level, String message, Throwable error, Map<String, String> mdc, Object... args) {
        Logger logger = context.getLogger("com.plasurf.test");
        LoggingEvent event = new LoggingEvent(Logger.class.getName(), logger, level, message, error,
                args.length == 0 ? null : args);
        event.setInstant(Instant.parse("2026-01-02T03:04:05.123456Z"));
        event.setThreadName("worker-1");
        event.setMDCPropertyMap(mdc);
        return event;
    }

    private void assertOneLine(String output) {
        assertThat(output).endsWith("\n");
        assertThat(output.substring(0, output.length() - 1)).doesNotContain("\n", "\r");
    }

    private JsonNode parse(String output) {
        return json.readTree(output);
    }
}
