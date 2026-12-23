package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.plasurf.api.auth.repository.ConsentDocumentVersionRepository;
import com.plasurf.api.common.error.ApiException;
import java.time.Clock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.CannotCreateTransactionException;

/** 기준: plasurf-docs design/api/authentication.md "동의 문서 원문 조회"(문서 메타데이터를 읽을 수 없으면 503) */
@DisplayName("동의 문서 원문 서비스")
class ConsentDocumentServiceTest {

    /** 연결을 얻지 못한 실패는 DataAccessException이 아니라 TransactionException이라 따로 본다. 쿼리 실패는 ConsentDocumentControllerTest가 본다. */
    @Test
    @DisplayName("DB 연결을 얻지 못하면 503 CONSENT_DOCUMENT_UNAVAILABLE이고 저장소를 부르지 않는다")
    void unavailableWithoutConnection() {
        ConsentDocumentVersionRepository repository = mock(ConsentDocumentVersionRepository.class);
        when(repository.findById(any())).thenThrow(new CannotCreateTransactionException("연결 없음"));
        ConsentDocumentService service = new ConsentDocumentService(repository, key -> {
            throw new AssertionError("저장소를 불렀다");
        }, Clock.systemUTC());

        ApiException thrown = catchThrowableOfType(ApiException.class, () -> service.readPublished("terms", "v1"));

        assertThat(thrown.status().value()).isEqualTo(503);
        assertThat(thrown.code()).isEqualTo("CONSENT_DOCUMENT_UNAVAILABLE");
    }
}
