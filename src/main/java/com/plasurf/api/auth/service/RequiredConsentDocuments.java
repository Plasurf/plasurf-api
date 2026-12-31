package com.plasurf.api.auth.service;

import com.plasurf.api.auth.entity.ConsentDocumentVersion;
import com.plasurf.api.auth.repository.ConsentDocumentVersionRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 가입에 필요한 동의 문서. 가입 상태 조회와 가입 완료가 같은 목록을 쓴다. */
@Slf4j
@Service
@RequiredArgsConstructor
public class RequiredConsentDocuments {

    /**
     * 가입에 필요한 문서 종류. 응답도 이 순서로 나간다. 목록에 없는 코드의 행은 필수 동의로 다루지 않는다.
     * 위치정보 이용약관(locationInformation)은 가입이 아니라 현재 위치 기능을 쓰기 전에 받으므로 넣지 않는다.
     * 근거: plasurf-docs design/data-model.md "동의 문서 종류"
     */
    private static final List<String> REQUIRED_CODES = List.of("termsOfService", "privacy");

    private final ConsentDocumentVersionRepository consentDocumentVersionRepository;

    /**
     * now에 적용 중인 필수 문서를 문서 표의 순서로 돌려준다.
     * 한 종류라도 빠지면 가입을 받지 않는다. 동의를 받지 않은 계정이 생기지 않게 하기 위해서다.
     * 운영자가 문서를 등록해야 풀리므로 ERROR로 남긴다.
     * 근거: plasurf-docs design/api/authentication.md "가입 완료 조건"
     *
     * @throws ApiException 503 SERVICE_UNAVAILABLE
     */
    public List<ConsentDocumentVersion> findInEffectAt(Instant now) {
        Map<String, ConsentDocumentVersion> inEffect = consentDocumentVersionRepository.findInEffectAt(now).stream()
                .collect(Collectors.toMap(ConsentDocumentVersion::getConsentCode, Function.identity()));
        List<String> missing = REQUIRED_CODES.stream()
                .filter(code -> !inEffect.containsKey(code))
                .toList();
        if (!missing.isEmpty()) {
            log.error("적용 중인 필수 동의 문서가 없어 가입을 막는다: codes={}", missing);
            throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
        }
        return REQUIRED_CODES.stream().map(inEffect::get).toList();
    }
}
