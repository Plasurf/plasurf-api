package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.LoginThrottleScope;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 회원(MEMBER) 로그인 실패 집계. 근거: plasurf-docs design/authentication.md "로그인 실패 제한", design/data-model.md login_throttles
 *
 * JPA 엔티티 대신 SQL을 쓴다. 이유: 실패 누적은 INSERT ... ON CONFLICT DO UPDATE 한 문장이어야 한다(문서).
 *   행을 읽고 계산해 쓰면 동시 실패가 서로를 덮고, 없는 행은 잠글 수도 없다.
 * 시각은 OffsetDateTime(UTC)으로 넘긴다. PostgreSQL 드라이버가 Instant를 받지 않는다.
 */
@Repository
@RequiredArgsConstructor
public class LoginThrottleRepository {

    // 아래 식은 모두 갱신 전 행(t)을 본다. PostgreSQL의 UPDATE SET은 모든 식을 갱신 전 값으로 계산한다.
    /** 워커가 아직 없어 expires_at이 지난 행이 남는다. 정리된 것과 같게 새 행처럼 본다(penalty 0부터). */
    private static final String EXPIRED = "t.expires_at <= :now";
    /** 구간은 [시작, 시작 + 15분)이다. 구간이 지나면 이번 실패로 구간과 횟수를 새로 시작한다. */
    private static final String RESTARTS = "(" + EXPIRED + " OR t.window_started_at + make_interval(secs => :windowSeconds) <= :now)";
    private static final String COUNT = "(CASE WHEN " + RESTARTS + " THEN 1 ELSE t.failure_count + 1 END)";
    private static final String BLOCKS = "(" + COUNT + " >= :threshold)";
    private static final String PENALTY = "(CASE WHEN " + EXPIRED + " THEN 0 ELSE t.penalty_level END)";
    /** 첫 대기 × 2^penalty, 최대 대기까지. 지수는 20에서 멈춰 넘침을 막는다(그 전에 최대 대기에 닿는다). */
    /** 차단 시작은 행의 마지막 실패보다 앞서지 않는다. 늦은 시각의 실패가 먼저 반영된 뒤 이른 시각의 실패가 차단을 채워도 대기가 짧아지지 않게(PR #36 리뷰). */
    private static final String BLOCK_START = "GREATEST(t.last_failed_at, :now)";
    private static final String BLOCK_END = "(" + BLOCK_START + " + make_interval(secs => LEAST(:firstWaitSeconds * power(2, LEAST(" + PENALTY
            + ", 20)), :maxWaitSeconds)))";
    private static final String BLOCKED_UNTIL = "(CASE WHEN " + BLOCKS + " THEN " + BLOCK_END
            + " WHEN " + EXPIRED + " THEN NULL ELSE t.blocked_until END)";

    /**
     * 차단되면 failure_count를 0으로, penalty_level을 하나 올린다. 구간 시작은 그대로 둔다(문서가 바꾸라고 하지 않는다).
     * last_failed_at과 expires_at은 뒤로 가지 않는다. 동시 요청은 잡은 시각 순서와 다르게 반영될 수 있어(늦은 시각이 먼저 커밋),
     *   그냥 :now로 쓰면 마지막 실패 뒤 24시간 전에 집계가 정리될 수 있다(PR #36 리뷰).
     * WHERE: 차단 중인 시도는 집계하지 않는다. 차단 확인을 함께 통과한 동시 요청이 차단 뒤에 기록해도 행이 바뀌지 않는다.
     */
    private static final String RECORD_FAILURE = """
            INSERT INTO login_throttles AS t (realm, scope_type, scope_key, window_started_at, failure_count, penalty_level,
                    blocked_until, last_failed_at, expires_at)
            VALUES (:realm, :scopeType, :scopeKey, :now, 1, 0, NULL, :now, :now + make_interval(secs => :retentionSeconds))
            ON CONFLICT (realm, scope_type, scope_key) DO UPDATE SET
                window_started_at = CASE WHEN %1$s THEN :now ELSE t.window_started_at END,
                failure_count = CASE WHEN %2$s THEN 0 ELSE %3$s END,
                penalty_level = CASE WHEN %2$s THEN %4$s + 1 ELSE %4$s END,
                blocked_until = %5$s,
                last_failed_at = GREATEST(t.last_failed_at, :now),
                expires_at = GREATEST(t.expires_at, :now + make_interval(secs => :retentionSeconds), %5$s)
            WHERE t.blocked_until IS NULL OR t.blocked_until <= :now
            """.formatted(RESTARTS, BLOCKS, COUNT, PENALTY, BLOCKED_UNTIL);

    private final JdbcClient jdbc;

    /** 지금 차단 중인 행의 차단 종료 시각. 두 키 중 차단된 것만 나온다. */
    public List<Instant> findBlockEnds(byte[] accountKey, byte[] sourceKey, Instant now) {
        return jdbc.sql("""
                        SELECT blocked_until FROM login_throttles
                        WHERE realm = :realm AND blocked_until > :now
                          AND ((scope_type = 'ACCOUNT' AND scope_key = :accountKey) OR (scope_type = 'SOURCE' AND scope_key = :sourceKey))
                        """)
                .param("realm", LoginThrottleScope.MEMBER_REALM)
                .param("now", utc(now))
                .param("accountKey", accountKey)
                .param("sourceKey", sourceKey)
                .query(OffsetDateTime.class)
                .list()
                .stream()
                .map(OffsetDateTime::toInstant)
                .toList();
    }

    public void recordFailure(LoginThrottleScope scope, byte[] scopeKey, Instant now) {
        jdbc.sql(RECORD_FAILURE)
                .param("realm", LoginThrottleScope.MEMBER_REALM)
                .param("scopeType", scope.name())
                .param("scopeKey", scopeKey)
                .param("now", utc(now))
                .param("windowSeconds", scope.getWindow().toSeconds())
                .param("threshold", scope.getThreshold())
                .param("firstWaitSeconds", scope.getFirstWait().toSeconds())
                .param("maxWaitSeconds", scope.getMaxWait().toSeconds())
                .param("retentionSeconds", LoginThrottleScope.RETENTION.toSeconds())
                .update();
    }

    public void delete(LoginThrottleScope scope, byte[] scopeKey) {
        jdbc.sql("DELETE FROM login_throttles WHERE realm = :realm AND scope_type = :scopeType AND scope_key = :scopeKey")
                .param("realm", LoginThrottleScope.MEMBER_REALM)
                .param("scopeType", scope.name())
                .param("scopeKey", scopeKey)
                .update();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
