package com.plasurf.api.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 기준: plasurf-docs infrastructure/operations.md "로그" (추적 ID를 별도 필드에 기록한다).
 * 헤더 형식은 W3C Trace Context의 traceparent다.
 */
@DisplayName("요청 필터의 추적 ID")
class RequestIdFilterTest {

    private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
    private static final String PARENT_ID = "b7ad6b7169203331";

    private final RequestIdFilter filter = new RequestIdFilter();

    @Test
    @DisplayName("traceparent의 추적 ID를 요청 ID와 따로 넣고 요청이 끝나면 지운다")
    void putsTraceId() throws Exception {
        Map<String, String> inside = mdcDuring("00-" + TRACE_ID + "-" + PARENT_ID + "-01");

        assertThat(inside).containsEntry("traceId", TRACE_ID);
        assertThat(inside.get("requestId")).startsWith("req_");
        assertThat(MDC.get("traceId")).isNull();
        assertThat(MDC.get("requestId")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "00-0af7651916cd43dd8448eb211c80319-b7ad6b7169203331-01",
        "00-0af7651916cd43dd8448eb211c80319c0-b7ad6b7169203331-01",
        "00-0AF7651916CD43DD8448EB211C80319C-b7ad6b7169203331-01",
        "00-0af7651916cd43dd8448eb211c80319g-b7ad6b7169203331-01",
        "00-00000000000000000000000000000000-b7ad6b7169203331-01",
        "00-0af7651916cd43dd8448eb211c80319c-0000000000000000-01",
        "00-0af7651916cd43dd8448eb211c80319c-b7ad6b716920333-01",
        "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331",
        "ff-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01",
        "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01\n{\"severity\":\"ERROR\"}",
        "00-0af7651916cd43dd\n448eb211c80319c-b7ad6b7169203331-01",
        "00-\"0af7651916cd43dd8448eb211c80319\"-b7ad6b7169203331-01",
        " x00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"
    })
    @DisplayName("형식이 틀린 traceparent는 버려 MDC에 아무 값도 남기지 않는다")
    void dropsMalformed(String header) throws Exception {
        Map<String, String> inside = mdcDuring(header);

        assertThat(inside).containsOnlyKeys("requestId");
    }

    @Test
    @DisplayName("traceparent가 없는 다음 요청에 앞 요청의 추적 ID가 남지 않는다")
    void doesNotLeakToNextRequest() throws Exception {
        mdcDuring("00-" + TRACE_ID + "-" + PARENT_ID + "-01");

        Map<String, String> next = mdcDuring(null);

        assertThat(next).containsOnlyKeys("requestId");
    }

    private Map<String, String> mdcDuring(String traceparent) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        if (traceparent != null) {
            request.addHeader("traceparent", traceparent);
        }
        Map<String, String> inside = new HashMap<>();
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res) {
                inside.putAll(MDC.getCopyOfContextMap());
            }
        });
        return inside;
    }
}
