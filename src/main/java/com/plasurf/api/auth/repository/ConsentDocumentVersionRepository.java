package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.ConsentDocumentVersion;
import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface ConsentDocumentVersionRepository extends JpaRepository<ConsentDocumentVersion, ConsentDocumentVersion.Key> {

    /**
     * 문서 종류별로 now까지 적용된 버전 중 effective_at이 가장 늦은 것. 적용 시작이 now와 같으면 포함한다.
     * 근거: plasurf-docs design/data-model.md consent_document_versions
     * 종류별 하나: 스키마의 UNIQUE (consent_code, effective_at)로 같은 시각의 두 버전이 없다.
     * 순서: 코드 순. 가입의 필수 목록과 응답 순서는 RequiredConsentDocuments가 정한다.
     */
    @Query("""
            select c from ConsentDocumentVersion c
            where c.effectiveAt = (
                select max(latest.effectiveAt) from ConsentDocumentVersion latest
                where latest.consentCode = c.consentCode and latest.effectiveAt <= :now)
            order by c.consentCode
            """)
    List<ConsentDocumentVersion> findInEffectAt(Instant now);
}
