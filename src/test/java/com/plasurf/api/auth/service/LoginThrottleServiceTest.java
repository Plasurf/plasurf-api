package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.plasurf.api.auth.entity.LoginThrottleScope;
import com.plasurf.api.auth.entity.SourceAddress;
import com.plasurf.api.auth.repository.LoginThrottleRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.support.Counters;
import com.plasurf.api.support.PostgresTestDatabase;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 로그인 실패 누적, 차단, 초기화를 실제 PostgreSQL로 확인한다. 판단은 SQL(LoginThrottleRepository)에 있어 DB 없이는 볼 수 없다.
 * 시각은 인자로 넘겨 고정한다. 행 상태는 login_throttles를 직접 읽어 본다.
 * 기준: plasurf-docs design/authentication.md "로그인 실패 제한" 회원 표(ACCOUNT 15분 5회 → 1분, 최대 15분 / SOURCE 15분 100회 → 15분, 최대 1시간,
 *       반복 차단마다 두 배, expires_at = max(마지막 실패 + 24시간, blocked_until)), design/data-model.md login_throttles.
 *       expires_at이 지난 행을 새 행처럼 보는 것은 워커가 없어서다(2026-12-11 D3 작업 지시).
 */
@SpringBootTest
@Import(PostgresTestDatabase.class)
@DisplayName("로그인 실패 제한")
class LoginThrottleServiceTest {

    private static final Instant T = Instant.parse("2026-12-11T03:00:00Z");
    private static final SourceAddress SOURCE = SourceAddress.resolve(List.of(), "192.0.2.1");

    @Autowired
    LoginThrottleService service;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    LoginThrottleRepository repository;

    @Autowired
    MeterRegistry meters;

    private LoginThrottleService.Keys keys;

    @BeforeEach
    void setUp() {
        clear();
        keys = service.keysOf("member@example.com", SOURCE);
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("4회 실패까지는 막지 않고 5회째에 1분 차단한다. 횟수는 0, 단계는 1, 정리 시각은 마지막 실패 + 24시간")
    void blocksAccountOnFifthFailure() {
        fail(keys, 4, T);
        assertThat(retryAfter(keys, T)).as("4회 실패 뒤").isEmpty();

        fail(keys, 1, T);

        assertThat(retryAfter(keys, T)).contains(Duration.ofMinutes(1));
        Map<String, Object> row = row("ACCOUNT", keys.account());
        assertThat(row.get("failure_count")).isEqualTo(0);
        assertThat(row.get("penalty_level")).isEqualTo(1);
        assertThat(instant(row, "blocked_until")).isEqualTo(T.plus(Duration.ofMinutes(1)));
        assertThat(instant(row, "expires_at")).isEqualTo(T.plus(Duration.ofHours(24)));
    }

    @Test
    @DisplayName("구간 시작 + 15분 정각의 실패는 새 구간의 1회다")
    void restartsWindowAtBoundary() {
        fail(keys, 4, T);

        fail(keys, 1, T.plus(Duration.ofMinutes(15)));

        assertThat(retryAfter(keys, T.plus(Duration.ofMinutes(15)))).isEmpty();
        Map<String, Object> row = row("ACCOUNT", keys.account());
        assertThat(row.get("failure_count")).isEqualTo(1);
        assertThat(instant(row, "window_started_at")).isEqualTo(T.plus(Duration.ofMinutes(15)));
    }

    @Test
    @DisplayName("구간이 끝나기 1마이크로초 전의 실패는 같은 구간이라 5회째로 차단한다")
    void countsJustBeforeBoundary() {
        Instant last = T.plus(Duration.ofMinutes(15)).minusNanos(1_000);
        fail(keys, 4, T);

        fail(keys, 1, last);

        assertThat(retryAfter(keys, last)).contains(Duration.ofMinutes(1));
    }

    @Test
    @DisplayName("ACCOUNT 반복 차단은 1, 2, 4, 8분으로 두 배가 되고 15분에서 멈춘다")
    void doublesAccountWaitUpToMax() {
        Instant at = T;
        for (long minutes : new long[] {1, 2, 4, 8, 15, 15}) {
            fail(keys, 5, at);

            Instant blockedUntil = instant(row("ACCOUNT", keys.account()), "blocked_until");
            assertThat(Duration.between(at, blockedUntil)).as("%s의 차단", at).isEqualTo(Duration.ofMinutes(minutes));
            at = blockedUntil;
        }
    }

    @Test
    @DisplayName("SOURCE는 100회째에 15분 차단하고 30, 60분으로 두 배가 되어 1시간에서 멈춘다. 이메일이 모두 달라도 같다")
    void doublesSourceWaitUpToMax() {
        Instant at = T;
        int user = 0;
        for (long minutes : new long[] {15, 30, 60, 60}) {
            for (int i = 0; i < 99; i++) {
                fail(service.keysOf("user" + user++ + "@example.com", SOURCE), 1, at);
            }
            assertThat(retryAfter(service.keysOf("other@example.com", SOURCE), at)).as("%s의 99회 실패 뒤", at).isEmpty();
            fail(service.keysOf("user" + user++ + "@example.com", SOURCE), 1, at);

            Instant blockedUntil = instant(row("SOURCE", keys.source()), "blocked_until");
            assertThat(Duration.between(at, blockedUntil)).as("%s의 차단", at).isEqualTo(Duration.ofMinutes(minutes));
            at = blockedUntil;
        }
    }

    @Test
    @DisplayName("정리 시각 1마이크로초 전의 차단은 단계가 이어져 2분이다")
    void keepsPenaltyBeforeExpiry() {
        fail(keys, 5, T);
        Instant beforeExpiry = T.plus(Duration.ofHours(24)).minusNanos(1_000);

        fail(keys, 5, beforeExpiry);

        assertThat(retryAfter(keys, beforeExpiry)).contains(Duration.ofMinutes(2));
    }

    @Test
    @DisplayName("정리 시각이 지난 행은 새 행처럼 단계 0부터 세어 다시 1분이다")
    void resetsExpiredRow() {
        fail(keys, 5, T);
        Instant expiry = T.plus(Duration.ofHours(24));

        fail(keys, 4, expiry);
        assertThat(row("ACCOUNT", keys.account()).get("failure_count")).as("새 구간의 횟수").isEqualTo(4);
        fail(keys, 1, expiry);

        assertThat(retryAfter(keys, expiry)).contains(Duration.ofMinutes(1));
        assertThat(row("ACCOUNT", keys.account()).get("penalty_level")).isEqualTo(1);
    }

    @Test
    @DisplayName("차단 중인 시도는 집계하지 않는다: 차단 중에 기록해도 행이 그대로다")
    void ignoresFailuresWhileBlocked() {
        fail(keys, 5, T);
        Map<String, Object> blocked = row("ACCOUNT", keys.account());

        fail(keys, 3, T.plusSeconds(30));

        assertThat(row("ACCOUNT", keys.account())).isEqualTo(blocked);
    }

    @Test
    @DisplayName("Retry-After는 이메일과 출처 차단 종료 중 늦은 값까지다. 다른 이메일도 출처 차단이면 막는다")
    void waitsForLaterBlock() {
        fail(keys, 5, T);
        for (int i = 0; i < 95; i++) {
            fail(service.keysOf("user" + i + "@example.com", SOURCE), 1, T);
        }
        Instant now = T.plusSeconds(10);

        assertThat(retryAfter(keys, now)).contains(Duration.ofMinutes(15).minusSeconds(10));
        assertThat(retryAfter(service.keysOf("nobody@example.com", SOURCE), now)).contains(Duration.ofMinutes(15).minusSeconds(10));
        assertThat(retryAfter(service.keysOf("member@example.com", SourceAddress.resolve(List.of(), "192.0.2.2")), now))
                .as("이메일 차단만 남은 다른 출처").contains(Duration.ofSeconds(50));
    }

    @Test
    @DisplayName("성공하면 ACCOUNT 행만 지우고 SOURCE 집계는 남긴다")
    void clearsOnlyAccount() {
        fail(keys, 3, T);

        transaction.executeWithoutResult(status -> service.clearAccount(keys));

        assertThat(count("ACCOUNT", keys.account())).isZero();
        assertThat(row("SOURCE", keys.source()).get("failure_count")).isEqualTo(3);
    }

    @Test
    @DisplayName("같은 키의 동시 실패도 하나도 빠지지 않고 쌓인다")
    void accumulatesConcurrentFailures() {
        CompletableFuture<?>[] failures = IntStream.range(0, 4)
                .mapToObj(i -> CompletableFuture.runAsync(() -> service.recordFailure(keys, T)))
                .toArray(CompletableFuture[]::new);

        CompletableFuture.allOf(failures).join();

        assertThat(row("ACCOUNT", keys.account()).get("failure_count")).isEqualTo(4);
        assertThat(row("SOURCE", keys.source()).get("failure_count")).isEqualTo(4);
    }

    @Test
    @DisplayName("늦은 시각의 실패가 먼저 반영돼도 마지막 실패 시각과 정리 시각은 뒤로 가지 않는다")
    void keepsLatestFailureTimeWhenOutOfOrder() {
        Instant later = T.plusSeconds(10);
        fail(keys, 1, later);

        fail(keys, 1, T);

        Map<String, Object> row = row("ACCOUNT", keys.account());
        assertThat(row.get("failure_count")).isEqualTo(2);
        assertThat(instant(row, "last_failed_at")).isEqualTo(later);
        assertThat(instant(row, "expires_at")).isEqualTo(later.plus(Duration.ofHours(24)));
    }

    @Test
    @DisplayName("이른 시각의 실패가 늦게 반영돼 차단을 채워도 차단은 마지막 실패 시각부터 1분이다")
    void blocksFromLatestFailureWhenOutOfOrder() {
        Instant later = T.plusSeconds(10);
        fail(keys, 4, later);

        fail(keys, 1, T);

        Map<String, Object> row = row("ACCOUNT", keys.account());
        assertThat(instant(row, "blocked_until")).isEqualTo(later.plus(Duration.ofMinutes(1)));
        assertThat(instant(row, "last_failed_at")).isEqualTo(later);
    }

    @Test
    @DisplayName("저장소는 새 행의 첫 실패, 쌓이는 중, 차단 중(바뀐 행 없음)에는 거짓이고 새 차단을 만든 실패만 참이다")
    void reportsOnlyNewBlock() {
        List<Boolean> blocked = IntStream.range(0, 6)
                .mapToObj(i -> repository.recordFailure(LoginThrottleScope.ACCOUNT, keys.account(), T))
                .toList();

        assertThat(blocked).containsExactly(false, false, false, false, true, false);
        // 차단이 끝난 뒤의 첫 실패는 있던 행을 바꾸지만 새 차단이 아니다.
        assertThat(repository.recordFailure(LoginThrottleScope.ACCOUNT, keys.account(), T.plus(Duration.ofMinutes(1)))).isFalse();
    }

    @Test
    @DisplayName("차단 지표는 새 차단을 만든 실패에서 범위마다 한 번 센다. 차단 중의 실패는 세지 않는다")
    void countsNewBlocks() {
        double account = blocks("ACCOUNT");
        double source = blocks("SOURCE");

        fail(keys, 4, T);
        assertThat(blocks("ACCOUNT")).as("4회 실패 뒤").isEqualTo(account);
        fail(keys, 4, T);

        assertThat(blocks("ACCOUNT")).isEqualTo(account + 1);
        assertThat(blocks("SOURCE")).isEqualTo(source);
        for (int i = 0; i < 95; i++) {
            fail(service.keysOf("user" + i + "@example.com", SOURCE), 1, T);
        }
        assertThat(blocks("SOURCE")).isEqualTo(source + 1);
        assertThat(blocks("ACCOUNT")).isEqualTo(account + 1);
    }

    @Test
    @DisplayName("바깥 트랜잭션이 커밋된 뒤에 센다")
    void countsAfterCommit() {
        double before = blocks("ACCOUNT");

        transaction.executeWithoutResult(status -> {
            fail(keys, 5, T);
            assertThat(blocks("ACCOUNT")).as("커밋 전").isEqualTo(before);
        });

        assertThat(blocks("ACCOUNT")).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("바깥 트랜잭션이 롤백되면 세지 않는다")
    void skipsRolledBackBlock() {
        double before = blocks("ACCOUNT");

        transaction.executeWithoutResult(status -> {
            fail(keys, 5, T);
            status.setRollbackOnly();
        });

        assertThat(count("ACCOUNT", keys.account())).isZero();
        assertThat(blocks("ACCOUNT")).isEqualTo(before);
    }

    private double blocks(String scope) {
        return Counters.value(meters, "plasurf.login.blocks", "realm", "MEMBER", "scope", scope);
    }

    private void fail(LoginThrottleService.Keys target, int times, Instant at) {
        for (int i = 0; i < times; i++) {
            service.recordFailure(target, at);
        }
    }

    private Optional<Duration> retryAfter(LoginThrottleService.Keys target, Instant now) {
        ApiException blocked = catchThrowableOfType(ApiException.class, () -> service.checkNotBlocked(target, now));
        if (blocked == null) {
            return Optional.empty();
        }
        assertThat(blocked.code()).isEqualTo("LOGIN_RATE_LIMITED");
        return blocked.retryAfter();
    }

    private Map<String, Object> row(String scopeType, byte[] key) {
        return jdbc.queryForMap("SELECT window_started_at, failure_count, penalty_level, blocked_until, last_failed_at, expires_at "
                + "FROM login_throttles WHERE realm = 'MEMBER' AND scope_type = ? AND scope_key = ?", scopeType, key);
    }

    private int count(String scopeType, byte[] key) {
        return jdbc.queryForObject("SELECT count(*) FROM login_throttles WHERE realm = 'MEMBER' AND scope_type = ? AND scope_key = ?",
                Integer.class, scopeType, key);
    }

    private static Instant instant(Map<String, Object> row, String column) {
        return ((Timestamp) row.get(column)).toInstant();
    }

    private void clear() {
        jdbc.update("DELETE FROM login_throttles");
    }
}
