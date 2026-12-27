package com.plasurf.api.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 모든 요청에 요청 ID를 발급해 응답 헤더, 오류 본문, 로그에 같은 값으로 쓴다.
 *
 * 근거: plasurf-docs design/api/README.md "오류와 재시도", infrastructure/operations.md "로그"
 * 주의: 클라이언트가 보낸 X-Request-Id는 쓰지 않는다. 문서상 서버가 발급하는 값이고,
 *       받은 값을 쓰면 로그에 임의 문자열이 들어갈 수 있다.
 *
 * 추적 ID는 Cloud Run이 넣는 traceparent에서 읽어 로그에만 쓴다(Cloud Trace 연결). 요청 ID로는 쓰지 않는다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Request-Id";
    public static final String MDC_KEY = "requestId";
    public static final String ATTRIBUTE = RequestIdFilter.class.getName() + ".requestId";
    public static final String TRACE_MDC_KEY = "traceId";

    // 클라이언트도 보낼 수 있는 헤더라 W3C 형식(버전 00)과 전부 맞을 때만 쓴다. 모두 0인 ID는 W3C에서 무효다.
    private static final Pattern TRACEPARENT =
            Pattern.compile("00-(?!0{32})([0-9a-f]{32})-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = "req_" + UUID.randomUUID();
        request.setAttribute(ATTRIBUTE, requestId);
        // 본문을 쓰기 전에 넣어야 성공, 오류, 본문 없는 응답 모두에 붙는다.
        response.setHeader(HEADER, requestId);
        MDC.put(MDC_KEY, requestId);
        putTraceId(request.getHeader("traceparent"));
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
            MDC.remove(TRACE_MDC_KEY);
        }
    }

    private static void putTraceId(String traceparent) {
        if (traceparent == null) {
            return;
        }
        Matcher matcher = TRACEPARENT.matcher(traceparent);
        if (matcher.matches()) {
            MDC.put(TRACE_MDC_KEY, matcher.group(1));
        }
    }

    public static String current(HttpServletRequest request) {
        Object value = request.getAttribute(ATTRIBUTE);
        return value != null ? value.toString() : MDC.get(MDC_KEY);
    }
}
