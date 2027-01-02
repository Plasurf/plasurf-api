package com.plasurf.api.auth.service;

import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.auth.entity.PasswordResetScope;
import com.plasurf.api.auth.entity.SourceAddress;
import com.plasurf.api.auth.repository.PasswordResetRequestRepository;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** 근거: plasurf-docs design/authentication.md "비밀번호 재설정 요청 한도" */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("재설정 링크 요청 한도")
class PasswordResetThrottleTest {

    private static final String EMAIL = "member@example.com";
    private static final SourceAddress SOURCE = new SourceAddress("203.0.113.1");

    @Autowired
    PasswordResetThrottle throttle;

    @Autowired
    PasswordResetRequestDigester digester;

    @Autowired
    PasswordResetRequestRepository repository;

    @Autowired
    FixedTestClock.Adjustable clock;

    /** 회원 계정은 집계 행을 지울 수 없어 스키마 소유 계정으로 비운다. */
    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();

    @BeforeEach
    @AfterEach
    void clear() {
        owner.update("DELETE FROM password_reset_requests");
        clock.reset();
    }

    @Test
    @DisplayName("같은 이메일은 3건까지이고, 4건째는 출처에만 기록한다")
    void limitsEmail() {
        for (int i = 0; i < 3; i++) {
            assertThat(throttle.tryRecord(EMAIL, SOURCE)).isTrue();
        }

        assertThat(throttle.tryRecord(EMAIL, SOURCE)).isFalse();
        assertThat(rows("EMAIL")).isEqualTo(3);
        assertThat(rows("SOURCE")).isEqualTo(4);
    }

    @Test
    @DisplayName("같은 출처는 20건까지이고, 21건째는 어느 범위에도 기록하지 않는다")
    void limitsSource() {
        for (int i = 0; i < 20; i++) {
            assertThat(throttle.tryRecord(i + EMAIL, SOURCE)).isTrue();
        }

        assertThat(throttle.tryRecord(EMAIL, SOURCE)).isFalse();
        assertThat(rows("SOURCE")).isEqualTo(20);
        assertThat(rows("EMAIL")).isEqualTo(20);
    }

    @Test
    @DisplayName("기록은 정확히 60분이 되면 집계에서 빠지고, 그 직전까지는 센다. 막힌 요청은 시각을 미루지 않는다")
    void window() {
        for (int i = 0; i < 3; i++) {
            throttle.tryRecord(EMAIL, SOURCE);
        }

        clock.set(NOW.plus(Duration.ofMinutes(60)).minusNanos(1_000));
        assertThat(throttle.tryRecord(EMAIL, SOURCE)).isFalse();
        clock.set(NOW.plus(Duration.ofMinutes(60)));

        assertThat(throttle.tryRecord(EMAIL, SOURCE)).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"EMAIL", "SOURCE"})
    @DisplayName("한 자리 남은 한도에 동시에 들어온 요청은 하나만 통과한다")
    void concurrent(PasswordResetScope scope) throws Exception {
        boolean byEmail = scope == PasswordResetScope.EMAIL;
        byte[] key = digester.digest(scope, byEmail ? EMAIL : SOURCE.value());
        for (int i = 0; i < scope.getLimit() - 1; i++) {
            repository.insert(scope, key, NOW);
        }
        // 공유하는 범위만 같고 나머지 범위는 요청마다 다르게 해서, 확인하려는 잠금 하나에서만 만나게 한다.
        IntFunction<Boolean> request = i -> byEmail
                ? throttle.tryRecord(EMAIL, new SourceAddress("203.0.113." + (10 + i)))
                : throttle.tryRecord(i + EMAIL, SOURCE);

        List<Future<Boolean>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            // 삽입만 막는다. 잠금이 없으면 모두가 확인을 통과한 뒤 여기서 기다리게 된다.
            try (HeldLock lock = HeldLock.on("LOCK TABLE password_reset_requests IN SHARE ROW EXCLUSIVE MODE")) {
                for (int i = 0; i < 4; i++) {
                    int number = i;
                    results.add(pool.submit(() -> request.apply(number)));
                }
                lock.awaitWaiters(4);
            }
        }

        int accepted = 0;
        for (Future<Boolean> result : results) {
            accepted += result.get(10, TimeUnit.SECONDS) ? 1 : 0;
        }
        assertThat(accepted).isEqualTo(1);
    }

    @ParameterizedTest(name = "길이 {0}")
    @ValueSource(ints = {0, 31, 40})
    @DisplayName("집계 키가 32바이트보다 짧거나 공백뿐이면 만들 수 없다")
    void rejectsWeakKey(int length) {
        String key = length == 40 ? " ".repeat(length) : "k".repeat(length);

        assertThatThrownBy(() -> new PasswordResetRequestDigester(key)).isInstanceOf(IllegalArgumentException.class);
    }

    private int rows(String scopeType) {
        return owner.queryForObject("SELECT count(*) FROM password_reset_requests WHERE scope_type = ?", Integer.class, scopeType);
    }
}
