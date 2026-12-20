package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.AccessSessionResponse;
import com.plasurf.api.auth.dto.LoginRequest;
import com.plasurf.api.auth.dto.ProfileSwitchRequest;
import com.plasurf.api.auth.dto.RefreshedSession;
import com.plasurf.api.auth.dto.SessionRefreshRequest;
import com.plasurf.api.auth.entity.SourceAddress;
import com.plasurf.api.auth.service.MemberLoginService;
import com.plasurf.api.auth.service.MemberSessionService;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.token.WithdrawalRecoveryTokens;
import com.plasurf.api.common.web.AllowedOrigins;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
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
    private final MemberLoginService memberLoginService;
    private final AllowedOrigins allowedOrigins;
    private final MemberPrincipalResolver memberPrincipalResolver;
    private final Clock clock;

    /**
     * 근거: signInWithPassword. 브라우저의 Origin을 확인한다(openapi description). 본문 형식 오류(400)는 Spring이 먼저 판단한다(갱신과 같다).
     * 접속 출처는 X-Forwarded-For 끝에서 두 번째 값이고, 값이 둘 미만이거나 IP가 아니면 접속 주소다(SourceAddress).
     * 실패(401, 429)는 예외로 끝나 Set-Cookie가 없다. 탈퇴 예약 중(409)만 복구 쿠키를 넣는다. 응답에 먼저 붙여 두면 예외 처리 뒤에도 나간다(로그아웃과 같다).
     * 쿠키는 가입 완료와 같고 Max-Age는 응답을 만드는 지금부터 세션 만료까지다.
     */
    @PostMapping
    ResponseEntity<AccessSessionResponse> login(
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest servletRequest,
            HttpServletResponse response) {
        allowedOrigins.verify(origin);
        SourceAddress source = SourceAddress.resolve(
                Collections.list(servletRequest.getHeaders("X-Forwarded-For")), servletRequest.getRemoteAddr());
        return switch (memberLoginService.login(request.email(), request.password(), source)) {
            case MemberLoginService.SignedIn signedIn -> signedIn(signedIn);
            case MemberLoginService.RecoveryRequired(WithdrawalRecoveryTokens.Issued token) -> {
                response.addHeader(HttpHeaders.SET_COOKIE, MemberCookies.recovery(token.value(), remainingUntil(token.expiresAt())).toString());
                throw new ApiException(ErrorCode.WITHDRAWAL_PENDING);
            }
        };
    }

    private ResponseEntity<AccessSessionResponse> signedIn(MemberLoginService.SignedIn signedIn) {
        Duration refreshMaxAge = Duration.between(clock.instant(), signedIn.login().refreshExpiresAt());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.SET_COOKIE, MemberCookies.of(MemberCookies.REFRESH_NAME, signedIn.login().refreshToken(), refreshMaxAge).toString())
                .body(new AccessSessionResponse(signedIn.login().accessToken(), signedIn.login().accessExpiresAt(), signedIn.profileId()));
    }

    /**
     * 근거: refreshSession. 쿠키로 인증하는 상태 변경이라 출처를 검증한다(infrastructure/deployment.md "쿠키와 요청 출처 검증").
     * 본문 형식 오류(400)는 Spring이 이 메서드 전에 판단해 출처와 쿠키보다 먼저 나간다. 쿠키가 없을 때도 문서의 401이 나가도록 required = false.
     * 성공하면 갱신 쿠키를 교체한다. 실패는 예외로 끝나 Set-Cookie가 없으므로 현재 쿠키가 남는다("세션 사용 규칙": 실패한 갱신은 쿠키를 교체하지 않는다).
     * 쿠키 Max-Age는 새 갱신 토큰 만료(세션의 이른 만료)까지다(design/authentication.md "회원 세션과 갱신").
     * 남은 수명은 응답을 만드는 지금 다시 계산한다. 서비스가 잠금 뒤에 판단한 시각 기준이면 그 뒤 처리 시간만큼 Max-Age가 길어진다.
     * 그사이 만료가 지났으면 0으로 둬 브라우저가 쿠키를 바로 버리게 한다(PR #34 2차 리뷰). Duration이 음수면 ResponseCookie가 Max-Age를 빼 세션 쿠키가 된다.
     */
    @PostMapping("/refresh")
    ResponseEntity<AccessSessionResponse> refresh(
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            @CookieValue(name = MemberCookies.REFRESH_NAME, required = false) String token,
            @Valid @RequestBody SessionRefreshRequest request) {
        allowedOrigins.verify(origin);
        RefreshedSession refreshed = memberSessionService.refresh(token, request.profileId());
        Duration refreshMaxAge = remainingUntil(refreshed.login().refreshExpiresAt());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.SET_COOKIE, MemberCookies.of(MemberCookies.REFRESH_NAME, refreshed.login().refreshToken(), refreshMaxAge).toString())
                .body(AccessSessionResponse.of(refreshed));
    }

    /** 음수면 ResponseCookie가 Max-Age를 빼 세션 쿠키가 되므로 0으로 둔다(refresh 주석). */
    private Duration remainingUntil(Instant expiresAt) {
        Duration remaining = Duration.between(clock.instant(), expiresAt);
        return remaining.isNegative() ? Duration.ZERO : remaining;
    }

    /**
     * 근거: signOut, design/api/authentication.md "로그아웃" (plasurf-docs PR #7)
     * 인증 수단: 갱신 쿠키가 있으면 쿠키만 본다(출처 검증 403 포함). 쿠키가 없을 때만 Bearer Access JWT를 MemberPrincipalResolver 규칙으로 본다.
     *   그래서 MemberPrincipal을 인자로 받지 않는다. 인자로 받으면 쿠키 요청에도 JWT 검증이 먼저 돈다. 둘 다 없으면 401 AUTHENTICATION_REQUIRED.
     *   빈 쿠키 값도 쿠키가 온 것으로 본다(갱신과 같이 401 SESSION_UNAVAILABLE).
     * 쿠키 경로의 401 SESSION_UNAVAILABLE에도 쿠키 제거를 넣는다(문서). 오류 본문은 GlobalExceptionHandler가 만들고,
     *   Set-Cookie는 예외 처리 전에 응답에 붙여 둔 것이 그대로 나간다. 403과 다른 오류는 쿠키를 그대로 둔다(상태를 바꾸지 않는 거절).
     * 성공하면 어느 경로든 204와 쿠키 제거. 지울 때도 발급 때와 같은 이름, 경로, 속성이다(MemberCookies).
     */
    @DeleteMapping
    ResponseEntity<Void> logout(
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            @CookieValue(name = MemberCookies.REFRESH_NAME, required = false) String token,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            HttpServletResponse response) {
        if (token != null) {
            allowedOrigins.verify(origin);
            try {
                memberSessionService.logout(token);
            } catch (ApiException e) {
                if (ErrorCode.SESSION_UNAVAILABLE.name().equals(e.code())) {
                    response.addHeader(HttpHeaders.SET_COOKIE, clearedRefreshCookie());
                }
                throw e;
            }
        } else {
            MemberPrincipal member = memberPrincipalResolver.resolve(authorization);
            memberSessionService.logoutSession(member.sessionId());
        }
        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.SET_COOKIE, clearedRefreshCookie())
                .build();
    }

    private static String clearedRefreshCookie() {
        return MemberCookies.of(MemberCookies.REFRESH_NAME, "", Duration.ZERO).toString();
    }

    /**
     * 근거: switchActiveProfile, design/api/authentication.md "현재 탭의 프로필 전환".
     * 회원 권한: MemberPrincipal 인자(MemberPrincipalResolver)가 토큰, 계정, 토큰 프로필을 확인한다(401, 409).
     *   인자를 본문보다 앞에 둬서 인증 오류가 본문 형식 오류(400)보다 먼저 나간다. Spring은 인자를 선언 순서대로 해석한다.
     * 출처 검증은 하지 않는다: 쿠키가 아니라 Authorization 헤더로 인증하므로 다른 사이트가 보낸 요청에 인증이 실리지 않는다.
     * 갱신 토큰을 바꾸지 않으므로 Set-Cookie가 없다.
     */
    @PostMapping("/profile")
    ResponseEntity<AccessSessionResponse> switchProfile(MemberPrincipal member, @Valid @RequestBody ProfileSwitchRequest request) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(memberSessionService.switchProfile(member.accountId(), member.sessionId(), member.authVersion(), request.profileId()));
    }
}
