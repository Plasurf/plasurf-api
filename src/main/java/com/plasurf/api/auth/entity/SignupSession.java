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
 * 가입이 끝나기 전 이메일 확인과 최종 제출을 묶는 임시 세션. 근거: plasurf-docs design/data-model.md signup_sessions
 *
 * provider, provider_subject(소셜 가입), consumed_at(가입 완료)은 그 기능을 만들 때 매핑한다. 지금은 늘 NULL로 저장된다.
 * 만료된 행은 worker-expire(plasurf-infra)가 지운다. 조회할 때는 expires_at을 직접 비교해야 한다.
 */
@Entity
@Table(name = "signup_sessions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SignupSession {

    /** 근거: plasurf-docs design/authentication.md "회원 가입과 동의" (초기 유효기간은 발급부터 30분) */
    public static final Duration LIFETIME = Duration.ofMinutes(30);

    /** 마이그레이션에 기본값이 없어 앱이 만든다. UUIDv7은 앞부분이 시각이라 새 행이 인덱스 끝에 붙는다. */
    @Id
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private byte[] sessionTokenHash;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false, updatable = false)
    private Instant expiresAt;

    private SignupSession(byte[] sessionTokenHash, Instant createdAt) {
        this.sessionTokenHash = sessionTokenHash;
        this.createdAt = createdAt;
        this.expiresAt = createdAt.plus(LIFETIME);
    }

    /**
     * 시각은 PostgreSQL timestamptz가 저장하는 마이크로초까지만 쓴다.
     * 이유: 응답의 expiresAt과 나중에 DB에서 읽은 값이 나노초 차이로 달라지지 않게 한다.
     */
    public static SignupSession start(byte[] sessionTokenHash, Instant now) {
        return new SignupSession(sessionTokenHash, now.truncatedTo(ChronoUnit.MICROS));
    }
}
