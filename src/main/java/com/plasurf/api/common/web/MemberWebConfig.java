package com.plasurf.api.common.web;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** MemberPrincipal 인자 해석기를 등록한다. */
@Configuration(proxyBeanMethods = false)
@RequiredArgsConstructor
class MemberWebConfig implements WebMvcConfigurer {

    private final MemberPrincipalResolver memberPrincipalResolver;

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(memberPrincipalResolver);
    }
}
