package com.plasurf.api.auth.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

/**
 * 가입이 끝나기 전 이메일 확인과 최종 제출을 묶는 임시 세션. 근거: plasurf-docs design/data-model.md signup_sessions
 *
 * provider와 provider_subject는 소셜 가입 세션에만 있다. 가입 완료가 외부 식별자를 oauth_identities로 옮기고 두 칸을 비운다.
 * consumed_at도 가입 완료가 쓴다.
 * 만료된 행은 worker-expire(plasurf-infra)가 지운다. 조회할 때는 expires_at을 직접 비교해야 한다.
 * 주의: 외부 식별자를 로그에 넣지 않는다. 그래서 Lombok @ToString을 쓰지 않는다.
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

    /** 소셜 가입이면 공급자 이름. 스키마 CHECK: provider_subject와 함께 있거나 함께 NULL이다. */
    @Column
    private String provider;

    /** 소셜 가입이면 공급자가 발급한 사용자 식별자 */
    @Column
    private String providerSubject;

    @Column(insertable = false)
    private Instant consumedAt;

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

    /**
     * 연결된 계정이 없는 소셜 인증의 가입 세션. 근거: design/authentication.md "소셜 로그인과 연동"
     * 확인한 외부 식별자만 담는다. 공급자의 이메일은 담지 않는다.
     */
    public static SignupSession startSocial(byte[] sessionTokenHash, String provider, String providerSubject, Instant now) {
        SignupSession session = start(sessionTokenHash, now);
        session.provider = Objects.requireNonNull(provider);
        session.providerSubject = Objects.requireNonNull(providerSubject);
        return session;
    }

    /**
     * 가입 쿠키가 필요한 API에서 이 세션을 쓸 수 있는가. 만료 시각과 같으면 이미 쓸 수 없다.
     * 근거: plasurf-docs design/api/authentication.md "회원 가입" (만료·소비된 세션은 SIGNUP_SESSION_UNAVAILABLE)
     */
    public boolean isUsableAt(Instant now) {
        return consumedAt == null && now.isBefore(expiresAt);
    }

    /**
     * 가입 완료가 계정 생성과 같은 트랜잭션에서 부른다. 근거: design/authentication.md "회원 가입과 동의" 2
     * 소셜 가입의 외부 식별자는 임시 행에서 지운다(같은 절). CHECK 때문에 공급자도 함께 비운다.
     * 주의: 그래서 소비한 뒤의 method()는 EMAIL이다. 가입 방식과 식별자는 부르기 전에 읽는다.
     */
    public void consume(Instant now) {
        consumedAt = now.truncatedTo(ChronoUnit.MICROS);
        provider = null;
        providerSubject = null;
    }

    /** 근거: plasurf-docs design/authentication.md "회원 가입과 동의" (소셜 가입이면 임시 세션에 제공자를 기록한다) */
    public SignupMethod method() {
        return provider == null ? SignupMethod.EMAIL : SignupMethod.SOCIAL;
    }
}
