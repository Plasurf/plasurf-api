package com.plasurf.api;

import com.plasurf.api.common.error.GlobalExceptionHandler;
import com.plasurf.api.common.web.RequestIdFilter;
import com.plasurf.api.config.ClockConfig;
import com.plasurf.api.infra.metrics.MetricsConfig;
import com.plasurf.api.infra.storage.CloudStorageObjects;
import java.sql.Connection;
import javax.sql.DataSource;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;

/**
 * media-processor의 빈. mediaprocessor 패키지와 아래에 적은 공통 클래스만 싣는다.
 *
 * 이유: 뺄 것을 적으면 새 회원 API 클래스가 저절로 처리기에 들어간다. 그래서 실을 것을 적는다.
 * mediaprocessor 밖의 빈이 필요하면 {@code @Import}에 더하고 MediaProcessorProfileTest의 허용 목록도 함께 고친다.
 */
@Configuration(proxyBeanMethods = false)
@Profile("mediaprocessor")
@Import({ClockConfig.class, RequestIdFilter.class, GlobalExceptionHandler.class, CloudStorageObjects.class, MetricsConfig.class})
@ComponentScan(
        basePackages = "com.plasurf.api.mediaprocessor",
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
class MediaProcessorBeans {

    /**
     * 시작할 때 DB에 한 번 붙어, 접속 정보가 틀리면 뜨지 않게 한다.
     *
     * 이유: 처리기는 JPA를 쓰지 않아 연결 풀이 첫 요청까지 만들어지지 않는다. 두면 잘못된 설정으로도 배포가 성공하고 알림만 실패한다.
     */
    @Bean
    InitializingBean databaseConnectionCheck(DataSource dataSource) {
        return () -> {
            try (Connection connection = dataSource.getConnection()) {
                // 빌릴 수 있으면 된다.
            }
        };
    }
}
