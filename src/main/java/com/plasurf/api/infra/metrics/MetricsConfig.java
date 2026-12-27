package com.plasurf.api.infra.metrics;

import com.plasurf.api.infra.storage.StorageAccessToken;
import io.micrometer.registry.otlp.OtlpMetricsSender;
import java.net.http.HttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.ConditionalOnEnabledMetricsExport;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 지표 전송은 Boot의 OTLP 자동 설정을 그대로 쓰고 전송기만 바꿔 끼운다. 보낼 지표, 간격, 리소스 속성은 application.yml에 있다.
 * 처리기는 {@code @Import}로 싣는다(MediaProcessorBeans).
 */
@Configuration(proxyBeanMethods = false)
public class MetricsConfig {

    /**
     * 조건은 Boot가 OTLP 전송을 켜는 조건과 같은 것을 쓴다. 따로 판단하면 Boot만 켜진 경우에 토큰 없는 기본 전송기가 쓰인다.
     * 그 전송기는 실패할 때 응답 본문을 로그에 남긴다.
     */
    @Bean
    @ConditionalOnEnabledMetricsExport("otlp")
    OtlpMetricsSender otlpMetricsSender(@Value("${plasurf.metrics.project-id:}") String projectId,
            @Value("${plasurf.metrics.location:}") String location) {
        if (projectId.isBlank() || location.isBlank()) {
            throw new IllegalStateException(
                    "지표를 켜면 PLASURF_METRICS_PROJECT_ID와 PLASURF_METRICS_LOCATION이 있어야 합니다");
        }
        // HTTP/1.1로 고정하고 리다이렉트를 따라가지 않는다(기본값). 이유는 infra/storage/CloudStorageLegalDocuments와 같다.
        return new GoogleMetricsSender(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
                new StorageAccessToken.ApplicationDefault(GoogleMetricsSender.SCOPE));
    }
}
