package com.plasurf.api.infra.oauth;

import java.util.Arrays;
import java.util.Optional;

/**
 * 소셜 로그인 공급자. code는 경로, 결과 화면의 provider 쿼리, DB 열에 쓰는 값이다.
 * 근거: plasurf-docs design/api/authentication.md "소셜 로그인과 연동", 스키마 CHECK(member_oauth_requests.provider)
 */
public enum OAuthProvider {
    KAKAO("kakao"),
    NAVER("naver"),
    GOOGLE("google");

    private final String code;

    OAuthProvider(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    /** 대소문자까지 같아야 한다. */
    public static Optional<OAuthProvider> fromCode(String code) {
        return Arrays.stream(values()).filter(provider -> provider.code.equals(code)).findFirst();
    }
}
