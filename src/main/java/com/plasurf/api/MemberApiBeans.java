package com.plasurf.api;

import org.springframework.boot.autoconfigure.AutoConfigurationExcludeFilter;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Profile;

/**
 * 회원 API의 빈. 프로필이 없을 때(테스트)도 싣는다. mediaprocessor 패키지만 빼고 모두 훑는다.
 *
 * 주의: 앞의 두 필터는 {@code @SpringBootApplication}이 붙이던 것이다. 빼면 테스트의 {@code @TestConfiguration}이 모든 컨텍스트에 실린다.
 */
@Configuration(proxyBeanMethods = false)
@Profile("!mediaprocessor")
@ComponentScan(
        basePackages = "com.plasurf.api",
        excludeFilters = {
            @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class),
            @ComponentScan.Filter(type = FilterType.CUSTOM, classes = AutoConfigurationExcludeFilter.class),
            @ComponentScan.Filter(type = FilterType.REGEX, pattern = "com\\.plasurf\\.api\\.mediaprocessor\\..*")
        })
class MemberApiBeans {
}
