package com.plasurf.api.mediaprocessor;

import com.plasurf.api.infra.metrics.MetricNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 변환 실패 지표. 처리기만 싣는다. 코드마다 시작할 때 0으로 등록한다.
 * 근거: plasurf-docs infrastructure/operations.md "앱에서 보내는 지표"
 */
@Component
class ConversionFailureMetrics {

    private final Map<ConversionResult.Failure, Counter> failures = new EnumMap<>(ConversionResult.Failure.class);

    ConversionFailureMetrics(MeterRegistry registry) {
        for (ConversionResult.Failure failure : ConversionResult.Failure.values()) {
            failures.put(failure, Counter.builder(MetricNames.MEDIA_CONVERSION_FAILURES)
                    .tags(MetricNames.CODE, failure.name())
                    .register(registry));
        }
    }

    /** FAILED를 저장해 커밋한 때 */
    void failed(ConversionResult.Failure failure) {
        failures.get(failure).increment();
    }
}
