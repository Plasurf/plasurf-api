package com.plasurf.api.common.log;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import com.plasurf.api.common.web.RequestIdFilter;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.JsonWriterStructuredLogFormatter;

/**
 * Cloud Logging이 읽는 한 줄 JSON. application.yml의 logging.structured.format.console에 이 클래스를 적어 쓴다.
 *
 * 이유: Boot 내장 형식은 심각도를 level: "WARN"으로 적어 Cloud Logging의 severity: "WARNING"이 되지 않는다.
 * 주의: MDC를 통째로 싣지 않고 아래에 적은 값만 싣는다. 나중에 누가 MDC에 넣은 값이 로그로 새지 않게 한다.
 * 근거: plasurf-docs infrastructure/operations.md "로그"
 */
public class CloudLoggingFormatter extends JsonWriterStructuredLogFormatter<ILoggingEvent> {

    /** 로그 한 건이 256KiB를 넘으면 Cloud Logging에서 사라지거나 나뉜다. */
    static final int MAX_STACK_TRACE_LENGTH = 100_000;

    public CloudLoggingFormatter() {
        super(JsonWriter.<ILoggingEvent>of(CloudLoggingFormatter::members).withNewLineAtEnd());
    }

    private static void members(JsonWriter.Members<ILoggingEvent> members) {
        members.add("time", event -> event.getInstant().toString());
        members.add("severity", event -> severity(event.getLevel()));
        members.add("message", ILoggingEvent::getFormattedMessage);
        members.add("logger", ILoggingEvent::getLoggerName);
        members.add("thread", ILoggingEvent::getThreadName);
        members.add("requestId", event -> event.getMDCPropertyMap().get(RequestIdFilter.MDC_KEY))
                .whenNotNull();
        members.add("logging.googleapis.com/trace",
                        event -> event.getMDCPropertyMap().get(RequestIdFilter.TRACE_MDC_KEY))
                .whenNotNull();
        // Error Reporting은 stack_trace 필드의 스택을 모은다.
        members.add("stack_trace", ILoggingEvent::getThrowableProxy)
                .whenNotNull()
                .as(CloudLoggingFormatter::stackTrace);
    }

    private static String severity(Level level) {
        if (level.isGreaterOrEqual(Level.ERROR)) {
            return "ERROR";
        }
        if (level.isGreaterOrEqual(Level.WARN)) {
            return "WARNING";
        }
        return level.isGreaterOrEqual(Level.INFO) ? "INFO" : "DEBUG";
    }

    private static String stackTrace(IThrowableProxy error) {
        String stackTrace = ThrowableProxyUtil.asString(error);
        if (stackTrace.length() <= MAX_STACK_TRACE_LENGTH) {
            return stackTrace;
        }
        // 이모지 같은 두 칸짜리 글자를 반으로 자르면 깨진 글자가 나간다.
        boolean splitsPair = Character.isHighSurrogate(stackTrace.charAt(MAX_STACK_TRACE_LENGTH - 1));
        return stackTrace.substring(0, splitsPair ? MAX_STACK_TRACE_LENGTH - 1 : MAX_STACK_TRACE_LENGTH);
    }
}
