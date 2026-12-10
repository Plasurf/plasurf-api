package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.UsernameCheckRequest;
import com.plasurf.api.auth.service.SignupSessionService;
import com.plasurf.api.common.web.AllowedOrigins;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.profile.dto.UsernameAvailabilityResponse;
import com.plasurf.api.profile.service.UsernameAvailabilityService;
import jakarta.validation.Valid;
import java.time.Clock;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/openapi/member/profiles.yaml checkUsername, design/api/profiles.md "사용자명 사용 가능 여부 확인"
 *
 * auth에 두는 이유: 지금 받는 권한이 가입 쿠키뿐이라 가입 쪽 진입점이다. 의존은 auth → profile 한쪽만 둔다
 * (가입 완료가 profile의 Username과 프로필 생성을 쓴다, 총괄 결정 2026-12-10).
 * 회원 Access JWT 권한은 공통 인증 처리가 생긴 뒤(가입 완료 이후) 붙인다.
 */
@RestController
@RequiredArgsConstructor
public class ProfileUsernameCheckController {

    private final SignupSessionService signupSessionService;
    private final UsernameAvailabilityService usernameAvailabilityService;
    private final AllowedOrigins allowedOrigins;
    private final Clock clock;

    /**
     * 쿠키로 인증하는 POST라 출처를 검증한다(infrastructure/deployment.md "쿠키와 요청 출처 검증").
     * 본문 형식 오류(400)는 Spring이 이 메서드 전에 판단해 출처와 쿠키보다 먼저 나간다(SignupSessionController와 같다).
     */
    @PostMapping(ApiPaths.V1 + "/profile-username-checks")
    ResponseEntity<UsernameAvailabilityResponse> check(
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            @CookieValue(name = SignupSessionController.COOKIE_NAME, required = false) String token,
            @Valid @RequestBody UsernameCheckRequest request) {
        allowedOrigins.verify(origin);
        signupSessionService.findUsable(token, clock.instant());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(usernameAvailabilityService.check(request.username()));
    }
}
