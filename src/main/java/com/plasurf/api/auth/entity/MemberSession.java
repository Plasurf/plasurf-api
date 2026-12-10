package com.plasurf.api.auth.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

/**
 * 회원의 로그인 한 번. id가 Access JWT의 sid다. 근거: plasurf-docs design/data-model.md member_sessions
 * 폐기 사유와 폐기하는 메서드는 로그아웃, 비밀번호 재설정을 만들 때 넣는다. 갱신은 폐기 시각만 읽는다.
 */
@Entity
@Table(name = "member_sessions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MemberSession {

    /** 근거: design/authentication.md "회원 세션과 갱신" (로그인 또는 마지막 성공한 갱신부터 7일, 로그인부터 최대 30일) */
    public static final Duration IDLE_LIFETIME = Duration.ofDays(7);
    public static final Duration MAX_LIFETIME = Duration.ofDays(30);

    @Id
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID accountId;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant lastSeenAt;

    @Column(nullable = false)
    private Instant idleExpiresAt;

    @Column(nullable = false, updatable = false)
    private Instant absoluteExpiresAt;

    /** 갱신에서는 읽기만 한다. 로그아웃과 비밀번호 재설정이 채운다. */
    @Column(insertable = false, updatable = false)
    private Instant revokedAt;

    public static MemberSession open(UUID accountId, Instant now) {
        MemberSession session = new MemberSession();
        session.accountId = accountId;
        session.createdAt = now.truncatedTo(ChronoUnit.MICROS);
        session.lastSeenAt = session.createdAt;
        session.idleExpiresAt = session.createdAt.plus(IDLE_LIFETIME);
        session.absoluteExpiresAt = session.createdAt.plus(MAX_LIFETIME);
        return session;
    }

    /**
     * 두 만료 중 이른 시각. 이때부터 이 세션으로 토큰을 발급할 수 없다. 갱신 토큰과 쿠키, Access JWT 만료가 이 시각을 넘지 않는다.
     * 근거: design/authentication.md "회원 세션과 갱신"
     */
    public Instant expiresAt() {
        return idleExpiresAt.isBefore(absoluteExpiresAt) ? idleExpiresAt : absoluteExpiresAt;
    }

    /** 폐기되지 않았고 두 만료 중 이른 시각 전이면 토큰을 발급할 수 있다. 만료 시각 정각부터는 발급할 수 없다. */
    public boolean isUsableAt(Instant now) {
        return revokedAt == null && now.isBefore(expiresAt());
    }

    /**
     * 갱신에 성공한 시각부터 유휴 만료를 7일로 늘린다. 최대 만료(로그인부터 30일)는 넘지 않는다.
     * 근거: design/authentication.md "회원 세션과 갱신"
     */
    public void extend(Instant now) {
        lastSeenAt = now.truncatedTo(ChronoUnit.MICROS);
        Instant idle = lastSeenAt.plus(IDLE_LIFETIME);
        idleExpiresAt = idle.isBefore(absoluteExpiresAt) ? idle : absoluteExpiresAt;
    }
}
