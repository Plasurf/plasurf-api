package com.plasurf.api.auth.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

/**
 * 게시된 동의 문서의 한 버전. 근거: plasurf-docs design/data-model.md consent_document_versions
 *
 * 관리자 백엔드가 게시하고 회원 백엔드는 읽기만 한다(infrastructure/postgresql.md "접근과 권한"). 그래서 @Immutable이다.
 * 가입 진행 상태에 필요한 컬럼만 매핑한다. 원문 키와 해시는 동의 저장(가입 완료) 때 필요하면 더한다.
 */
@Entity
@Table(name = "consent_document_versions")
@IdClass(ConsentDocumentVersion.Key.class)
@Immutable
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ConsentDocumentVersion {

    @Id
    private String consentCode;

    @Id
    private String version;

    private String title;

    private Instant effectiveAt;

    /** 복합 PK (consent_code, version) */
    public record Key(String consentCode, String version) implements Serializable {
    }
}
