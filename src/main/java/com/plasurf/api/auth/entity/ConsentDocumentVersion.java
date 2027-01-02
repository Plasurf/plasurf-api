package com.plasurf.api.auth.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

/**
 * 게시된 동의 문서의 한 버전. 근거: plasurf-docs design/data-model.md consent_document_versions
 *
 * 관리자 백엔드가 게시하고 회원 백엔드는 읽기만 한다(infrastructure/postgresql.md "접근과 권한"). 그래서 @Immutable이다.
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

    /** legal 버킷의 객체 키 */
    private String contentKey;

    /** 저장소에 보관한 파일 바이트 그대로의 SHA-256(32바이트). 밖에서는 matches로만 쓴다. */
    @Getter(AccessLevel.NONE)
    private byte[] contentHash;

    private Instant publishedAt;

    private Instant effectiveAt;

    /** 게시 시각이 now와 같으면 게시된 것이다. 적용 시작(effectiveAt)은 보지 않는다. 적용 전이거나 새 버전에 밀린 버전도 읽을 수 있다. */
    public boolean isPublishedAt(Instant now) {
        return !publishedAt.isAfter(now);
    }

    /** @param content 저장소에서 읽은 바이트. 문자열로 바꾸거나 줄바꿈을 고치기 전의 값이어야 한다 */
    public boolean matches(byte[] content) {
        try {
            return MessageDigest.isEqual(contentHash, MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 쓸 수 없다", e);
        }
    }

    /** 복합 PK (consent_code, version) */
    public record Key(String consentCode, String version) implements Serializable {
    }
}
