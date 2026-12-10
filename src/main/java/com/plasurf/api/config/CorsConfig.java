package com.plasurf.api.config;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.AllowedOrigins;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.RequestIdFilter;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.DefaultCorsProcessor;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.handler.AbstractHandlerMapping;

/**
 * 회원 웹(다른 출처)이 쿠키를 실어 회원 API를 부를 수 있게 CORS를 연다.
 *
 * 근거: plasurf-docs infrastructure/deployment.md "회원 API의 CORS와 쿠키"
 * 허용 메서드와 헤더는 Spring 기본값(GET, HEAD, POST와 요청한 헤더)이다. 문서에 값이 없어 PATCH, PUT, DELETE는 그 API를 만들 때 연다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AllowedOrigins.class)
class CorsConfig implements WebMvcConfigurer {

    /**
     * preflight 결과를 브라우저가 보관하는 시간(초). 문서는 캐시하라고만 한다.
     * 10분: 허용 출처를 바꾸면 늦어도 10분 뒤 반영되고, 화면 하나에서 같은 preflight를 되풀이하지 않는다.
     */
    static final long PREFLIGHT_MAX_AGE_SECONDS = 600;

    private final AllowedOrigins allowedOrigins;

    CorsConfig(AllowedOrigins allowedOrigins) {
        this.allowedOrigins = allowedOrigins;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping(ApiPaths.V1 + "/**")
                .allowedOrigins(allowedOrigins.values().toArray(String[]::new))
                .allowCredentials(true)
                .exposedHeaders(RequestIdFilter.HEADER, HttpHeaders.RETRY_AFTER)
                .maxAge(PREFLIGHT_MAX_AGE_SECONDS);
    }

    /** 모든 핸들러 매핑의 CORS 거절을 공통 오류 형식으로 바꾼다. */
    @Bean
    static BeanPostProcessor corsProcessorInstaller() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(Object bean, String beanName) {
                if (bean instanceof AbstractHandlerMapping mapping) {
                    mapping.setCorsProcessor(new RejectingCorsProcessor());
                }
                return bean;
            }
        };
    }

    /**
     * Spring 기본 처리는 거절할 때 403과 본문 "Invalid CORS request"를 직접 써서 공통 오류 형식을 건너뛴다.
     * 실제 요청은 예외를 던져 GlobalExceptionHandler가 403 FORBIDDEN 본문과 Cache-Control을 붙이게 한다.
     * preflight는 기본 처리(CORS 헤더 없는 403)를 그대로 둔다. preflight에서 던지면 컨트롤러 밖(PreFlightHandler)이라
     * 예외 처리기가 받지 못해 500이 된다(테스트로 확인). 브라우저는 preflight 본문을 읽지 않는다.
     */
    static class RejectingCorsProcessor extends DefaultCorsProcessor {

        private static final Logger log = LoggerFactory.getLogger(RejectingCorsProcessor.class);

        @Override
        protected boolean handleInternal(ServerHttpRequest request, ServerHttpResponse response,
                CorsConfiguration config, boolean preFlightRequest) throws IOException {
            if (!preFlightRequest && checkOrigin(config, request.getHeaders().getOrigin()) == null) {
                throw new ApiException(ErrorCode.FORBIDDEN);
            }
            return super.handleInternal(request, response, config, preFlightRequest);
        }

        @Override
        protected String checkOrigin(CorsConfiguration config, String requestOrigin) {
            String allowed = super.checkOrigin(config, requestOrigin);
            if (allowed == null && requestOrigin != null) {
                log.warn("허용하지 않은 출처의 CORS 요청을 거절했다: origin={}", requestOrigin.replaceAll("\\p{Cntrl}", "?"));
            }
            return allowed;
        }
    }
}
