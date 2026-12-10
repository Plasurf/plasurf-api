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
 * 회원 계정. 근거: plasurf-docs design/data-model.md accounts
 *
 * 가입에 필요한 컬럼만 매핑한다. 탈퇴 예약, 마감, 파기 시각은 ACTIVE에서 비어 있어야 해서(스키마 CHECK) 넣지 않는다.
 * 주의: 이메일을 로그에 넣지 않는다. 그래서 Lombok @ToString을 쓰지 않는다.
 */
@Entity
@Table(name = "accounts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Account {

    private static final String ACTIVE = "ACTIVE";

    @Id
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID id;

    private String email;

    private Instant emailVerifiedAt;

    @Column(nullable = false)
    private String status;

    /** 근거: data-model.md accounts.auth_version (기본값 1, 기존 Access JWT를 폐기할 때 올림) */
    @Column(nullable = false)
    private long authVersion;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    /** ACTIVE가 아니면(탈퇴 예약, 파기 중, 탈퇴) 회원 세션으로 토큰을 발급하지 않는다. 근거: design/authentication.md "회원 세션과 갱신" */
    public boolean isActive() {
        return ACTIVE.equals(status);
    }

    /**
     * 이메일 가입으로 만드는 활성 계정.
     *
     * @param email 정규화 이메일(EmailVerification.normalizeEmail). 확인 결과의 주소를 그대로 쓴다
     * @param emailVerifiedAt 이 주소의 소유 확인 시각(확인 결과의 verified_at)
     */
    public static Account register(String email, Instant emailVerifiedAt, Instant now) {
        Account account = new Account();
        account.email = email;
        account.emailVerifiedAt = emailVerifiedAt;
        account.status = ACTIVE;
        account.authVersion = 1;
        account.createdAt = now.truncatedTo(ChronoUnit.MICROS);
        account.updatedAt = account.createdAt;
        return account;
    }
}
