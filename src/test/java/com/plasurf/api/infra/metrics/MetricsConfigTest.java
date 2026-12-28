package com.plasurf.api.infra.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.registry.otlp.OtlpMetricsSender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 지표는 켰을 때만 보내고, 켰으면 프로젝트와 위치가 있어야 한다. 위치 속성이 없으면 Telemetry API가 거절한다. */
@DisplayName("지표 전송 설정")
class MetricsConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(MetricsConfig.class);

    @Test
    @DisplayName("끄면 전송기를 만들지 않고 프로젝트와 위치가 없어도 뜬다")
    void createsNothingWhenDisabled() {
        runner.withPropertyValues("management.otlp.metrics.export.enabled=false")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(OtlpMetricsSender.class));
    }

    @Test
    @DisplayName("켜고 프로젝트와 위치가 있으면 전송기를 만든다")
    void createsSender() {
        runner.withPropertyValues("management.otlp.metrics.export.enabled=true", "plasurf.metrics.project-id=p",
                        "plasurf.metrics.location=r")
                .run(context -> assertThat(context).hasSingleBean(GoogleMetricsSender.class));
    }

    @ParameterizedTest
    @DisplayName("켰는데 프로젝트나 위치가 비면 시작하지 않는다")
    @CsvSource({"'', r", "p, ''", "'  ', r"})
    void refusesBlankValues(String projectId, String location) {
        runner.withPropertyValues("management.otlp.metrics.export.enabled=true", "plasurf.metrics.project-id=" + projectId,
                        "plasurf.metrics.location=" + location)
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasStackTraceContaining("PLASURF_METRICS_PROJECT_ID"));
    }
}
