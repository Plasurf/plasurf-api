package com.plasurf.api.auth.controller;

import com.plasurf.api.common.web.ApiPaths;
import java.time.Duration;
import org.springframework.http.ResponseCookie;

/** 가입 쿠키, 회원 갱신 쿠키, OAuth 확인용 쿠키, 탈퇴 복구 쿠키를 같은 보안 속성으로 만든다. 가입 완료와 토큰 갱신이 같은 갱신 쿠키를 내보내서 한곳에 둔다. */
final class MemberCookies {

    /** 회원 갱신 쿠키 이름. 문서상 제안값이다(design/api/README.md "기본 주소와 인증"). */
    static final String REFRESH_NAME = "plasurf_refresh";

    /** 탈퇴 복구 쿠키 이름과 경로. 근거: design/authentication.md "탈퇴 복구 인증", infrastructure/deployment.md "쿠키와 요청 출처 검증" */
    static final String RECOVERY_NAME = "plasurf_withdrawal_recovery";
    static final String RECOVERY_PATH = ApiPaths.V1 + "/auth/withdrawal-recovery";

    /** 소셜 인증을 시작한 브라우저를 확인하는 쿠키. 브라우저에 하나만 있다. 근거: design/authentication.md "소셜 로그인과 연동" 1 */
    static final String OAUTH_NAME = "plasurf_oauth";

    private MemberCookies() {
    }

    /**
     * 속성 근거: infrastructure/deployment.md "쿠키와 요청 출처 검증" (Secure, HttpOnly, SameSite=Lax,
     * Path=/api/v1, Domain 생략. 지울 때도 발급 때와 같은 경로). 가입 쿠키의 Max-Age는 세션 유효기간과 같은 1800초(30분)다
     * (design/api/authentication.md "가입 세션 시작"). 만료된 세션의 쿠키를 브라우저가 계속 보내지 않게 한다. 지울 때는 0이다.
     */
    static ResponseCookie of(String name, String token, Duration maxAge) {
        return of(name, token, ApiPaths.V1, maxAge);
    }

    /** 복구 API에만 보내는 쿠키. 지울 때도 같은 경로다. */
    static ResponseCookie recovery(String token, Duration maxAge) {
        return of(RECOVERY_NAME, token, RECOVERY_PATH, maxAge);
    }

    private static ResponseCookie of(String name, String token, String path, Duration maxAge) {
        return ResponseCookie.from(name, token)
                .path(path)
                .secure(true)
                .httpOnly(true)
                .sameSite("Lax")
                .maxAge(maxAge)
                .build();
    }
}
