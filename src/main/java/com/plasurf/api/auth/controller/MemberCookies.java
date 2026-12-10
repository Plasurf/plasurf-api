package com.plasurf.api.auth.controller;

import com.plasurf.api.common.web.ApiPaths;
import java.time.Duration;
import org.springframework.http.ResponseCookie;

/** 가입 쿠키와 회원 갱신 쿠키를 같은 속성으로 만든다. 가입 완료와 토큰 갱신이 같은 갱신 쿠키를 내보내서 한곳에 둔다. */
final class MemberCookies {

    /** 회원 갱신 쿠키 이름. 문서상 제안값이다(design/api/README.md "기본 주소와 인증"). */
    static final String REFRESH_NAME = "plasurf_refresh";

    private MemberCookies() {
    }

    /**
     * 속성 근거: infrastructure/deployment.md "쿠키와 요청 출처 검증" (Secure, HttpOnly, SameSite=Lax,
     * Path=/api/v1, Domain 생략. 지울 때도 발급 때와 같은 경로). 가입 쿠키의 Max-Age는 문서에 없어 세션 유효기간(30분)과 같게 둔다.
     * 만료된 세션의 쿠키를 브라우저가 계속 보내지 않게 한다. 지울 때는 0이다.
     */
    static ResponseCookie of(String name, String token, Duration maxAge) {
        return ResponseCookie.from(name, token)
                .path(ApiPaths.V1)
                .secure(true)
                .httpOnly(true)
                .sameSite("Lax")
                .maxAge(maxAge)
                .build();
    }
}
