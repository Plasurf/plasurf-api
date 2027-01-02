package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.PasswordResetScope;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 회원(MEMBER) 재설정 링크 요청 집계. 회원 계정은 조회와 삽입만 할 수 있다(만료 행 정리는 worker).
 * 근거: plasurf-docs design/data-model.md password_reset_requests
 */
@Repository
@RequiredArgsConstructor
public class PasswordResetRequestRepository {

    private final JdbcClient jdbc;

    /**
     * 같은 집계 키의 확인과 기록을 트랜잭션 끝까지 한 줄로 세운다(트랜잭션 advisory lock). 셀 행이 없어도 잠글 수 있어야 해서다.
     * 키를 만드는 방식은 LoginThrottleRepository와 같고 이름만 다르다.
     */
    public void lock(PasswordResetScope scope, byte[] scopeKey) {
        jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(:key)")
                .param("key", lockKey(scope, scopeKey))
                .query(Integer.class)
                .single();
    }

    /** 집계에 드는 건수. requested_at 조건은 expires_at 조건과 같은 뜻이고(DB CHECK) 인덱스를 타려고 둔다. */
    public int count(PasswordResetScope scope, byte[] scopeKey, Instant now) {
        return jdbc.sql("""
                        SELECT count(*) FROM password_reset_requests
                        WHERE realm = :realm AND scope_type = :scopeType AND scope_key = :scopeKey
                          AND requested_at > :windowStart AND expires_at > :now
                        """)
                .param("realm", PasswordResetScope.MEMBER_REALM)
                .param("scopeType", scope.name())
                .param("scopeKey", scopeKey)
                .param("windowStart", now.minus(PasswordResetScope.WINDOW).atOffset(ZoneOffset.UTC))
                .param("now", now.atOffset(ZoneOffset.UTC))
                .query(Integer.class)
                .single();
    }

    /** @param requestedAt 마이크로초까지만 있는 시각. expires_at CHECK가 정확히 60분 뒤를 요구한다 */
    public void insert(PasswordResetScope scope, byte[] scopeKey, Instant requestedAt) {
        jdbc.sql("""
                        INSERT INTO password_reset_requests (id, realm, scope_type, scope_key, requested_at, expires_at)
                        VALUES (uuidv7(), :realm, :scopeType, :scopeKey, :requestedAt, :expiresAt)
                        """)
                .param("realm", PasswordResetScope.MEMBER_REALM)
                .param("scopeType", scope.name())
                .param("scopeKey", scopeKey)
                .param("requestedAt", requestedAt.atOffset(ZoneOffset.UTC))
                .param("expiresAt", requestedAt.plus(PasswordResetScope.WINDOW).atOffset(ZoneOffset.UTC))
                .update();
    }

    private static long lockKey(PasswordResetScope scope, byte[] scopeKey) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(("password_reset_requests:" + PasswordResetScope.MEMBER_REALM + ":" + scope.name() + ":")
                    .getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(digest.digest(scopeKey)).getLong();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256은 모든 JDK가 제공해야 한다", e);
        }
    }
}
