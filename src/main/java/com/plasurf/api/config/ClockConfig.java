package com.plasurf.api.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 현재 시각은 이 Clock으로만 얻는다. 테스트는 고정 Clock으로 바꾼다 (docs/code-guide.md "6. 의존성"). public인 이유: MediaProcessorBeans가 골라 싣는다. */
@Configuration(proxyBeanMethods = false)
public class ClockConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
