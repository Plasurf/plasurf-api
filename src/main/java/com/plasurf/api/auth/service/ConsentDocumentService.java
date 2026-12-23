package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.ConsentDocumentContentResponse;
import com.plasurf.api.auth.entity.ConsentDocumentVersion;
import com.plasurf.api.auth.repository.ConsentDocumentVersionRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.infra.storage.LegalDocuments;
import com.plasurf.api.infra.storage.LegalDocuments.Result.Found;
import com.plasurf.api.infra.storage.LegalDocuments.Result.Missing;
import com.plasurf.api.infra.storage.LegalDocuments.Result.TooLarge;
import com.plasurf.api.infra.storage.LegalDocuments.Result.Unavailable;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

/**
 * 게시된 동의 문서의 원문을 읽는다.
 * 근거: plasurf-docs design/api/authentication.md "동의 문서 원문 조회", design/data-model.md consent_document_versions
 */
@Service
@RequiredArgsConstructor
public class ConsentDocumentService {

    private static final Logger log = LoggerFactory.getLogger(ConsentDocumentService.class);

    private final ConsentDocumentVersionRepository consentDocumentVersionRepository;
    private final LegalDocuments legalDocuments;
    private final Clock clock;

    /**
     * 주의: @Transactional을 붙이지 않는다. 붙이면 저장소를 기다리는 동안(최대 5초) DB 연결을 쥐고 있어, 저장소 장애가 다른 API로 번진다.
     *       DB 조회는 리포지토리의 짧은 트랜잭션으로 끝난다.
     */
    public ConsentDocumentContentResponse readPublished(String code, String version) {
        ConsentDocumentVersion document = findPublished(code, version);
        return switch (legalDocuments.read(document.getContentKey())) {
            case Found(byte[] content) -> ConsentDocumentContentResponse.of(document, verifiedText(document, content));
            case Missing() -> throw corrupted(document, "MISSING");
            case TooLarge() -> throw corrupted(document, "TOO_LARGE");
            case Unavailable(String reason) -> {
                log.warn("동의 문서 원문을 읽지 못했다: code={}, version={}, reason={}", code, version, reason);
                throw unavailable();
            }
        };
    }

    private ConsentDocumentVersion findPublished(String code, String version) {
        try {
            return consentDocumentVersionRepository.findById(new ConsentDocumentVersion.Key(code, version))
                    .filter(document -> document.isPublishedAt(clock.instant()))
                    .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        } catch (DataAccessException | TransactionException e) {
            // 코드와 버전은 아직 DB에서 확인하지 못한 요청 값이라 남기지 않는다. 줄바꿈으로 가짜 로그 줄을 만들 수 있다.
            log.warn("동의 문서 버전을 조회하지 못했다: cause={}", e.getClass().getSimpleName());
            throw unavailable();
        }
    }

    /** 해시를 먼저 본다. 해시가 맞는데 UTF-8이 아니면 처음부터 잘못 올린 파일이다. */
    private String verifiedText(ConsentDocumentVersion document, byte[] content) {
        if (!document.matches(content)) {
            throw corrupted(document, "HASH_MISMATCH");
        }
        try {
            // new String()은 잘못된 바이트를 U+FFFD로 바꾸고 넘어가서 쓰지 않는다. 법률 문서가 깨진 채로 나간다.
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            throw corrupted(document, "NOT_UTF8");
        }
    }

    /** 다시 시도해도 풀리지 않고 운영자가 원문이나 행을 고쳐야 하므로 ERROR로 남긴다. */
    private static ApiException corrupted(ConsentDocumentVersion document, String reason) {
        log.error("동의 문서 원문을 쓸 수 없다: code={}, version={}, reason={}", document.getConsentCode(), document.getVersion(), reason);
        return unavailable();
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.CONSENT_DOCUMENT_UNAVAILABLE);
    }
}
