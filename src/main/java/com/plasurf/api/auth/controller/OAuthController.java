package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.OAuthStartRequest;
import com.plasurf.api.auth.dto.OAuthStartResponse;
import com.plasurf.api.auth.service.OAuthStartService;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.json.JsonBody;
import com.plasurf.api.common.web.AllowedOrigins;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.infra.oauth.OAuthProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** 근거: plasurf-docs design/api/openapi/member/authentication.yaml startOAuthLogin */
@RestController
@RequestMapping(ApiPaths.V1 + "/auth/oauth/{provider}")
@RequiredArgsConstructor
public class OAuthController {

    private final OAuthStartService startService;
    private final AllowedOrigins allowedOrigins;
    private final JsonMapper jsonMapper;

    /**
     * 검사 순서: provider 400 → 본문 형식 400(JSON이 아닌 Content-Type은 415) → Origin 403 → returnPath 400 → 공급자 설정 503 → 저장 503.
     * 본문은 없어도 된다.
     */
    @PostMapping("/login")
    ResponseEntity<OAuthStartResponse> login(
            @PathVariable String provider,
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            @RequestHeader(name = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
            @RequestBody(required = false) byte[] body) throws HttpMediaTypeNotSupportedException {
        OAuthProvider target = providerOf(provider);
        OAuthStartRequest request = OAuthStartRequest.parse(jsonMapper, JsonBody.absent(body, contentType) ? null : body);
        allowedOrigins.verify(origin);
        OAuthStartService.Started started = startService.start(target, request.validatedReturnPath());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.SET_COOKIE,
                        MemberCookies.of(MemberCookies.OAUTH_NAME, started.browserToken(), OAuthStartService.LIFETIME).toString())
                .body(new OAuthStartResponse(started.authorizationUrl()));
    }

    private static OAuthProvider providerOf(String code) {
        return OAuthProvider.fromCode(code).orElseThrow(() -> new ApiException(ErrorCode.VALIDATION_FAILED));
    }
}
