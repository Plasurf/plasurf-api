package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.ConsentDocumentContentResponse;
import com.plasurf.api.auth.service.ConsentDocumentService;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/authentication.md "동의 문서 원문 조회" */
@RestController
@RequestMapping(ApiPaths.V1 + "/consent-documents")
@RequiredArgsConstructor
class ConsentDocumentController {

    private final ConsentDocumentService consentDocumentService;

    /**
     * 공개 응답이다. 쿠키와 Authorization을 읽지 않는다. 공개 캐시가 한 사람의 응답을 다른 사람에게 주므로 인증에 따라 달라지면 안 된다.
     * CORS 헤더는 출처마다 다르지만 Vary: Origin이 함께 나가 캐시가 섞이지 않는다(config/CorsConfig의 CORS 처리기가 붙인다).
     */
    @GetMapping("/{code}/{version}")
    ResponseEntity<ConsentDocumentContentResponse> read(@PathVariable String code, @PathVariable String version) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PUBLIC_ONE_HOUR)
                .body(consentDocumentService.readPublished(code, version));
    }
}
