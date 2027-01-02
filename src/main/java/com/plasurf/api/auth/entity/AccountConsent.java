package com.plasurf.api.auth.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 계정이 동의한 문서 버전. 가입 확정에 쓴 실제 버전을 남긴다. 근거: plasurf-docs design/data-model.md account_consents */
@Entity
@Table(name = "account_consents")
@IdClass(AccountConsent.Key.class)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AccountConsent {

    @Id
    private UUID accountId;

    @Id
    private String consentCode;

    @Id
    private String version;

    private Instant acceptedAt;

    public AccountConsent(UUID accountId, ConsentDocumentVersion.Key document, Instant now) {
        this.accountId = accountId;
        this.consentCode = document.consentCode();
        this.version = document.version();
        this.acceptedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    /** 복합 PK (account_id, consent_code, version) */
    public record Key(UUID accountId, String consentCode, String version) implements Serializable {
    }
}
