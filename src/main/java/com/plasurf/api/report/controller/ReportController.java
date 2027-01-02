package com.plasurf.api.report.controller;

import com.plasurf.api.common.json.JsonBody;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.report.dto.ReportReceipt;
import com.plasurf.api.report.dto.ReportRequest;
import com.plasurf.api.report.service.ReportService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** 근거: plasurf-docs design/api/social.md "신고 접수", openapi member/reports.yaml submitReport */
@RestController
@RequiredArgsConstructor
public class ReportController {

    private final ReportService reportService;
    private final JsonMapper jsonMapper;

    /** 검사 순서: 인증(401, 409) → 본문 형식(400) → 이후는 ReportService.submit. 새 신고면 201, 기존 신고면 200이다. */
    @PostMapping(ApiPaths.V1 + "/reports")
    public ResponseEntity<ReportReceipt> submit(MemberPrincipal member, @RequestBody(required = false) byte[] body,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType) throws HttpMediaTypeNotSupportedException {
        JsonBody.require(body, contentType);
        ReportReceipt receipt = reportService.submit(member, ReportRequest.parse(jsonMapper, body));
        return ResponseEntity.status(receipt.alreadyReported() ? HttpStatus.OK : HttpStatus.CREATED)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(receipt);
    }
}
