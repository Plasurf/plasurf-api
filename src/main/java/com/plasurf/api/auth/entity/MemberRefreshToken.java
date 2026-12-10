package com.plasurf.api.auth.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

/**
 * 회원 세션의 갱신 토큰. 원문은 쿠키로만 주고 해시(RandomToken)만 저장한다. 근거: plasurf-docs design/data-model.md member_refresh_tokens
 * 소비, 폐기, 후속 토큰 컬럼은 토큰 갱신을 만들 때 매핑한다. 세션당 ACTIVE 하나는 부분 고유 인덱스(uq_refresh_active_session)가 지킨다.
 */
@Entity
@Table(name = "member_refresh_tokens")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MemberRefreshToken {

    private static final String ACTIVE = "ACTIVE";

    @Id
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
}
