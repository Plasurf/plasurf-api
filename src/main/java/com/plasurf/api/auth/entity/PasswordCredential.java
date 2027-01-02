package com.plasurf.api.auth.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * 이메일 로그인 비밀번호의 해시. 계정당 한 행. 근거: plasurf-docs design/data-model.md password_credentials
 * 주의: 해시도 로그에 넣지 않는다. 그래서 getter와 toString을 두지 않는다.
 */
@Entity
@Table(name = "password_credentials")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PasswordCredential {

    @Id
    private UUID accountId;

    private String passwordHash;

    private Instant createdAt;

    private Instant updatedAt;

    /** @param passwordHash PasswordHasher가 만든 Argon2id 인코딩 문자열 */
    public PasswordCredential(UUID accountId, String passwordHash, Instant now) {
        this.accountId = accountId;
        this.passwordHash = passwordHash;
        this.createdAt = now.truncatedTo(ChronoUnit.MICROS);
        this.updatedAt = this.createdAt;
    }

    /** 비밀번호 재설정으로 해시를 바꾼다. 근거: design/authentication.md "비밀번호 설정과 재설정" (기존 비밀번호가 있으면 해시를 갱신) */
    public void replace(String passwordHash, Instant now) {
        this.passwordHash = passwordHash;
        this.updatedAt = now.truncatedTo(ChronoUnit.MICROS);
    }
}
