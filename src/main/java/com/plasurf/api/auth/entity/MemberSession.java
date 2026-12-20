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
 * 폐기는 로그아웃, 비밀번호 재설정, 탈퇴 예약이 한다.
 */
@Entity
@Table(name = "member_sessions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MemberSession {

    /** 근거: design/authentication.md "회원 세션과 갱신" (로그인 또는 마지막 성공한 갱신부터 7일, 로그인부터 최대 30일) */
    public static final Duration IDLE_LIFETIME = Duration.ofDays(7);
    public static final Duration MAX_LIFETIME = Duration.ofDays(30);

    /**
     * 폐기 사유 코드(revoke_reason).
     * 근거: plasurf-docs 92358c8 design/data-model.md member_sessions (일반 로그아웃은 LOGOUT, 비밀번호 재설정으로 폐기한 세션은 PASSWORD_RESET,
     *   탈퇴 예약으로 폐기한 세션은 WITHDRAWAL)
     */
    public enum RevokeReason { LOGOUT, PASSWORD_RESET, WITHDRAWAL }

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

    /** 로그아웃, 비밀번호 재설정, 탈퇴 예약이 채운다. 열 때는 비어 있다. */
    @Column(insertable = false)
    private Instant revokedAt;

    @Column(insertable = false)
    private String revokeReason;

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

    /**
     * 일반 로그아웃으로 세션을 폐기한다. 이미 끝난 세션인지는 부르는 쪽이 isUsableAt으로 먼저 본다
     * (쿠키로 찾으면 401, Access JWT로 찾으면 바꾸지 않고 204라서 판단이 다르다).
     * 근거: design/api/authentication.md "로그아웃", design/data-model.md member_sessions.revoke_reason (일반 로그아웃은 LOGOUT, plasurf-docs PR #7)
     */
    public void revokeByLogout(Instant now) {
        revoke(RevokeReason.LOGOUT, now);
    }

    /** 이미 폐기된 세션은 부르는 쪽이 고르지 않는다(AccountAccessRevoker는 폐기되지 않은 세션만 잠근다). */
    public void revoke(RevokeReason reason, Instant now) {
        revokedAt = now.truncatedTo(ChronoUnit.MICROS);
        revokeReason = reason.name();
    }
}
