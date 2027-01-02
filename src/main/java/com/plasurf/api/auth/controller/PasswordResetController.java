package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.LinkStatusResponse;
import com.plasurf.api.auth.dto.LinkTokenRequest;
import com.plasurf.api.auth.dto.PasswordResetLinkRequest;
import com.plasurf.api.auth.dto.PasswordResetRequest;
import com.plasurf.api.auth.entity.SourceAddress;
import com.plasurf.api.auth.service.PasswordResetRequestService;
import com.plasurf.api.auth.service.PasswordResetService;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Collections;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/openapi/member/account-recovery.yaml requestPasswordReset, validatePasswordResetLink, setPasswordFromLink,
 *       design/api/authentication.md "비밀번호 설정 링크 요청", "회원 비밀번호 설정 링크 사전 확인", "새 비밀번호 설정"
 * 출처(Origin)는 검증하지 않는다: 쿠키로 인증하지 않고(security: []), 문서의 처리 조건에도 없다.
 */
@RestController
@RequestMapping(ApiPaths.V1 + "/auth")
@RequiredArgsConstructor
public class PasswordResetController {

    private final PasswordResetService passwordResetService;

    private final PasswordResetRequestService passwordResetRequestService;

    /** 형식만 보고 바로 202다. 계정, 한도, 발송 결과에 따라 달라지면 안 된다(문서). */
    @PostMapping("/password-reset-requests")
    ResponseEntity<Void> request(@Valid @RequestBody PasswordResetLinkRequest request, HttpServletRequest servletRequest) {
        SourceAddress source = SourceAddress.resolve(
                Collections.list(servletRequest.getHeaders("X-Forwarded-For")), servletRequest.getRemoteAddr());
        passwordResetRequestService.accept(request.email(), source);
        return ResponseEntity.accepted()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .build();
    }

    @PostMapping("/link-validations")
    ResponseEntity<LinkStatusResponse> validateLink(@Valid @RequestBody LinkTokenRequest request) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(passwordResetService.findLinkStatus(request.token()));
    }

    @PostMapping("/password-resets")
    ResponseEntity<Void> reset(@Valid @RequestBody PasswordResetRequest request) {
        passwordResetService.reset(request.token(), request.password());
        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .build();
    }
}
