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
 * 가입에 필요한 컬럼과 복구 마감(purge_after)을 매핑한다. 복구 마감은 읽기만 한다: 탈퇴 예약을 만들 때까지 이 앱은 쓰지 않고,
 *   가입은 ACTIVE라 비워야 한다(스키마 CHECK). 탈퇴 예약 시각과 파기 시각은 쓰는 곳이 없어 넣지 않는다.
 * 주의: 이메일을 로그에 넣지 않는다. 그래서 Lombok @ToString을 쓰지 않는다.
 */
@Entity
@Table(name = "accounts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Account {

    private static final String ACTIVE = "ACTIVE";
    private static final String WITHDRAWAL_PENDING = "WITHDRAWAL_PENDING";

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

    /** 탈퇴 복구 마감. 탈퇴 예약과 파기 중에만 있다. 근거: design/data-model.md accounts */
    @Column(insertable = false, updatable = false)
    private Instant purgeAfter;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    /** ACTIVE가 아니면(탈퇴 예약, 파기 중, 탈퇴) 회원 세션으로 토큰을 발급하지 않는다. 근거: design/authentication.md "회원 세션과 갱신" */
    public boolean isActive() {
        return ACTIVE.equals(status);
    }

    /**
     * 회원 비밀번호 재설정 링크를 쓸 수 있는 계정인가: ACTIVE이거나, 탈퇴 예약 중이고 복구 마감 전. 마감 정각부터는 아니다.
     * 근거: design/authentication.md "비밀번호 설정과 재설정" (재설정 링크 발급·사전 확인·제출은 ACTIVE 계정과 복구 마감 전의 WITHDRAWAL_PENDING 계정에 허용)
     */
    public boolean acceptsPasswordResetAt(Instant now) {
        return ACTIVE.equals(status) || (WITHDRAWAL_PENDING.equals(status) && now.isBefore(purgeAfter));
    }

    /**
     * 지금 등록된 이메일인가. 링크는 발급 당시 등록 이메일에 묶인다(design/data-model.md email_verifications PASSWORD_RESET).
     * @param email 정규화 이메일. 계정 이메일도 정규화해 저장한다
     */
    public boolean isRegisteredEmail(String email) {
        return this.email != null && this.email.equals(email);
    }

    /**
     * auth_version을 올려 이미 발급한 Access JWT를 모두 무효로 만든다. 세션과 갱신 토큰 폐기는 AccountAccessRevoker가 함께 한다.
     * 근거: design/data-model.md accounts.auth_version (기존 Access JWT를 폐기할 때 올림), design/authentication.md "비밀번호 설정과 재설정"
     */
    public void invalidateAccessTokens(Instant now) {
        authVersion++;
        updatedAt = now.truncatedTo(ChronoUnit.MICROS);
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
