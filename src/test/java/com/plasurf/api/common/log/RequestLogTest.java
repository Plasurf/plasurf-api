package com.plasurf.api.common.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.plasurf.api.common.error.GlobalExceptionHandler;
import com.plasurf.api.common.web.RequestIdFilter;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 500 오류의 로그 줄이 응답과 같은 요청 ID를 갖는지 확인한다. 기준: plasurf-docs infrastructure/operations.md "로그"
 *
 * 이유: 로그 형식을 JSON으로 켠 컨텍스트를 띄우면 그 설정이 JVM 전체에 남아 다른 테스트의 로그까지 바뀐다.
 * 그래서 서버를 띄우지 않고, 실제 출력처럼 로그를 남기는 스레드에서 형식을 적용해 모은다.
 */
@DisplayName("500 오류의 구조화 로그")
class RequestLogTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private final CloudLoggingFormatter formatter = new CloudLoggingFormatter();
    private final List<String> lines = new ArrayList<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            lines.add(formatter.format(event));
        }
    };

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    @Test
    @DisplayName("requestId가 응답 헤더, 본문과 같고 추적 ID와 스택이 같은 줄에 있다")
    void matchesResponse() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FailingController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new RequestIdFilter())
                .build();

        MockHttpServletResponse response = mvc.perform(get("/fail")
                        .header("traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(lines).hasSize(1);
        JsonNode line = json.readTree(lines.getFirst());
        String requestId = response.getHeader(RequestIdFilter.HEADER);
        assertThat(line.get("requestId").asString())
                .isEqualTo(requestId)
                .isEqualTo(json.readTree(response.getContentAsString()).get("requestId").asString());
        assertThat(line.get("severity").asString()).isEqualTo("ERROR");
        assertThat(line.get("logging.googleapis.com/trace").asString()).isEqualTo("0af7651916cd43dd8448eb211c80319c");
        assertThat(line.get("stack_trace").asString()).contains("IllegalStateException: 일부러 낸 오류");
    }

    @RestController
    static class FailingController {

        @GetMapping("/fail")
        String fail() {
            throw new IllegalStateException("일부러 낸 오류");
        }
    }
}
