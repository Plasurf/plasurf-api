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
 * 계정에 연결한 소셜 계정 식별자. 근거: plasurf-docs design/data-model.md oauth_identities
 * (provider, provider_subject)와 (account_id, provider)는 각각 고유하다.
 * 주의: 외부 식별자를 로그에 넣지 않는다. 그래서 getter와 toString을 두지 않는다.
 */
@Entity
@Table(name = "oauth_identities")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OAuthIdentity {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID accountId;

    @Column(nullable = false, updatable = false)
    private String provider;

    @Column(nullable = false, updatable = false)
    private String providerSubject;

    @Column(nullable = false, updatable = false)
    private Instant linkedAt;

    public OAuthIdentity(UUID accountId, String provider, String providerSubject, Instant now) {
        this.accountId = accountId;
        this.provider = provider;
        this.providerSubject = providerSubject;
        this.linkedAt = now.truncatedTo(ChronoUnit.MICROS);
    }
}
