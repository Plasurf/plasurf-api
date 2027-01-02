package com.plasurf.api.auth.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

/**
 * 회원 세션의 갱신 토큰. 원문은 쿠키로만 주고 해시(RandomToken)만 저장한다. 근거: plasurf-docs design/data-model.md member_refresh_tokens
 * 세션당 ACTIVE 하나는 부분 고유 인덱스(uq_refresh_active_session)가 지킨다. 폐기(REVOKED)는 로그아웃과 비밀번호 재설정이 한다.
 */
@Entity
@Table(name = "member_refresh_tokens")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MemberRefreshToken {

    private static final String ACTIVE = "ACTIVE";
    private static final String USED = "USED";
    private static final String REVOKED = "REVOKED";

    @Id
    @Getter
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID sessionId;

    @Column(nullable = false, updatable = false)
    private byte[] tokenHash;

    @Column(nullable = false)
    private String status;

    @Column(nullable = false, updatable = false)
    private Instant issuedAt;

    @Column(nullable = false, updatable = false)
    private Instant expiresAt;

    private Instant consumedAt;

    private Instant revokedAt;

    private UUID replacedById;

    /** @param expiresAt 세션의 이른 만료(MemberSession.expiresAt) */
    public static MemberRefreshToken issue(UUID sessionId, byte[] tokenHash, Instant now, Instant expiresAt) {
        MemberRefreshToken token = new MemberRefreshToken();
        token.sessionId = sessionId;
        token.tokenHash = tokenHash;
        token.status = ACTIVE;
        token.issuedAt = now.truncatedTo(ChronoUnit.MICROS);
        token.expiresAt = expiresAt;
        return token;
    }

    /** ACTIVE이고 만료 전이면 갱신에 쓸 수 있다. 소비(USED)나 폐기(REVOKED)된 토큰은 만료 전이어도 쓸 수 없다. */
    public boolean isUsableAt(Instant now) {
        return ACTIVE.equals(status) && now.isBefore(expiresAt);
    }

    /**
     * 회전으로 쓴 토큰을 USED로 바꾼다. 후속 토큰은 이 변경을 DB에 반영한 뒤에 넣어야 한다(uq_refresh_active_session).
     * 그래서 후속 토큰 연결(linkSuccessor)을 따로 둔다.
     */
    public void consume(Instant now) {
        status = USED;
        consumedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    /** 같은 세션에서 이 토큰 대신 발급한 토큰. 근거: design/data-model.md member_refresh_tokens.replaced_by_id */
    public void linkSuccessor(UUID successorId) {
        replacedById = successorId;
    }

    /**
     * 세션을 폐기할 때 그 세션의 ACTIVE 토큰을 REVOKED로 바꾼다. 소비(USED)와 달리 후속 토큰이 없다.
     * 근거: design/api/authentication.md "로그아웃" (활성 갱신 토큰을 REVOKED로), design/data-model.md member_refresh_tokens
     */
    public void revoke(Instant now) {
        status = REVOKED;
        revokedAt = now.truncatedTo(ChronoUnit.MICROS);
    }
}
