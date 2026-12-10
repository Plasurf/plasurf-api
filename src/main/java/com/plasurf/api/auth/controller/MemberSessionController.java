package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.AccessSessionResponse;
import com.plasurf.api.auth.dto.RefreshedSession;
import com.plasurf.api.auth.dto.SessionRefreshRequest;
import com.plasurf.api.auth.service.MemberSessionService;
import com.plasurf.api.common.web.AllowedOrigins;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import jakarta.validation.Valid;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/authentication.yaml, design/api/authentication.md "로그인과 현재 프로필" */
@RestController
@RequestMapping(ApiPaths.V1 + "/auth/session")
@RequiredArgsConstructor
public class MemberSessionController {

    private final MemberSessionService memberSessionService;
    private final AllowedOrigins allowedOrigins;
    private final Clock clock;

    /**
     * 근거: refreshSession. 쿠키로 인증하는 상태 변경이라 출처를 검증한다(infrastructure/deployment.md "쿠키와 요청 출처 검증").
     * 본문 형식 오류(400)는 Spring이 이 메서드 전에 판단해 출처와 쿠키보다 먼저 나간다. 쿠키가 없을 때도 문서의 401이 나가도록 required = false.
     * 성공하면 갱신 쿠키를 교체한다. 실패는 예외로 끝나 Set-Cookie가 없으므로 현재 쿠키가 남는다("세션 사용 규칙": 실패한 갱신은 쿠키를 교체하지 않는다).
     * 쿠키 Max-Age는 새 갱신 토큰 만료(세션의 이른 만료)까지다(design/authentication.md "회원 세션과 갱신").
     */
    @PostMapping("/refresh")
    ResponseEntity<AccessSessionResponse> refresh(
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            @CookieValue(name = MemberCookies.REFRESH_NAME, required = false) String token,
            @Valid @RequestBody SessionRefreshRequest request) {
        allowedOrigins.verify(origin);
        Instant now = clock.instant();
        RefreshedSession refreshed = memberSessionService.refresh(token, request.profileId(), now);
        Duration refreshMaxAge = Duration.between(now, refreshed.login().refreshExpiresAt());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.SET_COOKIE, MemberCookies.of(MemberCookies.REFRESH_NAME, refreshed.login().refreshToken(), refreshMaxAge).toString())
                .body(AccessSessionResponse.of(refreshed));
    }
}
