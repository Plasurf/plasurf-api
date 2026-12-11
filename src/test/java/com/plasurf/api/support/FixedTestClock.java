package com.plasurf.api.support;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * 회원 조회 API 테스트가 같이 쓰는 고정 시각. {@code @Import({PostgresTestDatabase.class, FixedTestClock.class})}로 쓴다.
 *
 * 이유: 테스트 클래스마다 중첩 @TestConfiguration으로 Clock을 두면 설정 내용이 같아도 클래스가 달라 Spring 테스트 컨텍스트가
 *       하나씩 더 생긴다. 컨텍스트마다 연결 풀(최대 5개)이 남아 있어, 피드 테스트를 더하자 뒤에 도는 MyNotificationsControllerTest가
 *       "Failed to obtain JDBC Connection"으로 실패했다(2026-12-11 ./gradlew build, 17건, 이슈 #52).
 *       같은 import 목록과 같은 @SpringBootTest 설정을 쓰는 테스트는 컨텍스트 하나를 같이 쓴다.
 * 주의: 이 시각을 바꾸면 이 설정을 쓰는 테스트가 모두 바뀐다. 다른 시각이 필요한 테스트는 따로 두되 컨텍스트가 하나 는다는 것을 감안한다.
 */
@TestConfiguration(proxyBeanMethods = false)
public class FixedTestClock {

    public static final Instant NOW = Instant.parse("2026-12-11T03:00:00Z");

    @Bean
    @Primary
    Adjustable fixedClock() {
        return new Adjustable();
    }

    /**
     * 평소에는 NOW에 멈춰 있는 시계. 요청 처리 중에 시각이 흐르는 경우(잠금을 기다리는 사이 기한이 지남)를 재현할 때만 set으로 옮긴다.
     * 주의: 컨텍스트를 같이 쓰는 다른 테스트도 이 시계를 본다. 옮긴 테스트는 끝날 때 반드시 reset한다(테스트는 한 JVM에서 차례로 돈다).
     */
    public static final class Adjustable extends Clock {

        private volatile Instant instant = NOW;

        public void set(Instant instant) {
            this.instant = instant;
        }

        public void reset() {
            this.instant = NOW;
        }

        @Override
        public Instant instant() {
            return instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant, zone);
        }
    }
}
