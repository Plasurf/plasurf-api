package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.AccessSessionResponse;
import com.plasurf.api.auth.dto.WithdrawalStatusResponse;
import com.plasurf.api.auth.service.MemberLoginService;
import com.plasurf.api.auth.service.WithdrawalRecoveryService;
import com.plasurf.api.common.web.AllowedOrigins;
import com.plasurf.api.common.web.CacheHeaders;
import java.time.Clock;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/openapi/member/account-recovery.yaml getWithdrawalRecoveryStatus, recoverWithdrawnAccount
 * 쿠키가 없을 때도 문서의 401이 나가도록 required = false. 실패는 예외로 끝나 Set-Cookie가 없다.
 */
@RestController
@RequestMapping(MemberCookies.RECOVERY_PATH)
@RequiredArgsConstructor
public class WithdrawalRecoveryController {

    private final WithdrawalRecoveryService withdrawalRecoveryService;
    private final AllowedOrigins allowedOrigins;
    private final Clock clock;

    /** 상태를 바꾸지 않아 출처를 검증하지 않는다(infrastructure/deployment.md "쿠키와 요청 출처 검증"은 상태 변경만 정한다). */
    @GetMapping
    ResponseEntity<WithdrawalStatusResponse> status(@CookieValue(name = MemberCookies.RECOVERY_NAME, required = false) String token) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(withdrawalRecoveryService.findStatus(token));
    }

    @PostMapping
    ResponseEntity<AccessSessionResponse> recover(
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            @CookieValue(name = MemberCookies.RECOVERY_NAME, required = false) String token) {
        allowedOrigins.verify(origin);
        MemberLoginService.SignedIn signedIn = withdrawalRecoveryService.recover(token);
        Duration refreshMaxAge = Duration.between(clock.instant(), signedIn.login().refreshExpiresAt());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.SET_COOKIE, MemberCookies.of(MemberCookies.REFRESH_NAME, signedIn.login().refreshToken(), refreshMaxAge).toString())
                .header(HttpHeaders.SET_COOKIE, MemberCookies.recovery("", Duration.ZERO).toString())
                .body(new AccessSessionResponse(signedIn.login().accessToken(), signedIn.login().accessExpiresAt(), signedIn.profileId()));
    }
}
