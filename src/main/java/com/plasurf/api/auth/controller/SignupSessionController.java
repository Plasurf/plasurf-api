package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.LinkStatusResponse;
import com.plasurf.api.auth.dto.SignupChallengeResponse;
import com.plasurf.api.auth.dto.SignupEmailRequest;
import com.plasurf.api.auth.dto.SignupEmailVerificationRequest;
import com.plasurf.api.auth.dto.SignupEmailVerifiedResponse;
import com.plasurf.api.auth.dto.SignupStatusResponse;
import com.plasurf.api.auth.dto.StartedSignupSession;
import com.plasurf.api.auth.entity.SignupSession;
import com.plasurf.api.auth.service.SignupEmailChallengeService;
import com.plasurf.api.auth.service.SignupEmailVerificationService;
import com.plasurf.api.auth.service.SignupSessionService;
import com.plasurf.api.common.web.AllowedOrigins;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/signup.yaml, design/api/authentication.md "회원 가입" */
@RestController
@RequestMapping(ApiPaths.V1 + "/signup-sessions")
@RequiredArgsConstructor
public class SignupSessionController {

    /**
     * 가입 쿠키 이름. 문서상 제안값이다(design/api/README.md "기본 주소와 인증", openapi/member/authentication.yaml "초안 이름").
     * 웹은 이 이름을 쓰지 않는다(HttpOnly). 바뀌면 여기만 고친다.
     */
    public static final String COOKIE_NAME = "plasurf_signup";

    private final SignupSessionService signupSessionService;
    private final SignupEmailChallengeService signupEmailChallengeService;
    private final SignupEmailVerificationService signupEmailVerificationService;
    private final AllowedOrigins allowedOrigins;

    /** 근거: startSignup. Origin이 없거나 허용 출처가 아니면 403 (infrastructure/deployment.md "쿠키와 요청 출처 검증") */
    @PostMapping
    ResponseEntity<LinkStatusResponse> start(@RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin) {
        allowedOrigins.verify(origin);
        StartedSignupSession started = signupSessionService.start();
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.SET_COOKIE, signupCookie(started.token()).toString())
                .body(new LinkStatusResponse(started.expiresAt()));
    }

    /**
     * 근거: getSignupStatus. 읽기만 하는 GET이라 출처 검증은 하지 않는다(infrastructure/deployment.md "쿠키와 요청 출처 검증": 대상은 상태 변경 요청).
     * 쿠키가 없을 때도 Spring 기본 400 대신 문서의 401이 나가도록 required = false로 받아 서비스가 판단한다.
     */
    @GetMapping("/current")
    ResponseEntity<SignupStatusResponse> current(@CookieValue(name = COOKIE_NAME, required = false) String token) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(signupSessionService.findCurrent(token));
    }

    /**
     * 근거: sendSignupCode. 쿠키로 인증하는 상태 변경이라 출처를 검증한다(infrastructure/deployment.md "쿠키와 요청 출처 검증").
     * 본문 형식 오류(400)는 Spring이 이 메서드 전에 판단해 출처와 쿠키보다 먼저 나간다.
     */
    @PostMapping("/current/email-challenges")
    ResponseEntity<SignupChallengeResponse> sendEmailChallenge(
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            @CookieValue(name = COOKIE_NAME, required = false) String token,
            @Valid @RequestBody SignupEmailRequest request) {
        allowedOrigins.verify(origin);
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(signupEmailChallengeService.send(token, request.email()));
    }

    /** 근거: verifySignupCode. 쿠키로 인증하는 상태 변경이라 출처를 검증한다(sendEmailChallenge와 같은 이유). */
    @PostMapping("/current/email-verifications")
    ResponseEntity<SignupEmailVerifiedResponse> verifyEmail(
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            @CookieValue(name = COOKIE_NAME, required = false) String token,
            @Valid @RequestBody SignupEmailVerificationRequest request) {
        allowedOrigins.verify(origin);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(signupEmailVerificationService.verify(token, request.challengeId(), request.code()));
    }

    /**
     * 속성 근거: infrastructure/deployment.md "쿠키와 요청 출처 검증" (Secure, HttpOnly, SameSite=Lax, Path=/api/v1, Domain 생략).
     * Max-Age는 문서에 없어 세션 유효기간(30분)과 같게 둔다. 만료된 세션의 쿠키를 브라우저가 계속 보내지 않게 한다.
     */
    private static ResponseCookie signupCookie(String token) {
        return ResponseCookie.from(COOKIE_NAME, token)
                .path(ApiPaths.V1)
                .secure(true)
                .httpOnly(true)
                .sameSite("Lax")
                .maxAge(SignupSession.LIFETIME)
                .build();
    }
}
