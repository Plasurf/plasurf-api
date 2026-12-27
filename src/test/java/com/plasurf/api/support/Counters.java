package com.plasurf.api.support;

import io.micrometer.core.instrument.MeterRegistry;

/** 카운터의 지금 값. 테스트 컨텍스트의 레지스트리는 여러 테스트가 같이 쓰므로 앞뒤 차이로 비교한다. */
public final class Counters {

    private Counters() {
    }

    /** 등록하지 않은 이름이나 라벨이면 실패한다. 라벨은 이름과 값을 번갈아 적는다. */
    public static double value(MeterRegistry registry, String name, String... tags) {
        return registry.get(name).tags(tags).counter().count();
    }
}
