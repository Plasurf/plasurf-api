package com.plasurf.api.auth.service;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 소셜 인증에서 쓰는 주소. 요청의 Host 헤더로 만들지 않는다.
 * 근거: plasurf-docs design/api/authentication.md "소셜 인증 결과 처리"
 *
 * 기본값을 여기에도 두는 이유: application-api.yml을 읽지 않는 실행(테스트, media-processor)에서도 같은 빈이 뜬다.
 * 형식은 스킴://호스트[:포트]다. 경로와 끝의 /를 받지 않는다. 틀리면 앱이 시작하지 않는다.
 *
 * @param webBaseUrl 결과 화면이 있는 회원 웹 주소
 * @param callbackBaseUrl 공급자가 돌려보낼 회원 API 주소
 */
@ConfigurationProperties("plasurf.oauth")
public record OAuthAddresses(
        @DefaultValue("https://plasurf.com") String webBaseUrl,
        @DefaultValue("https://api.plasurf.com") String callbackBaseUrl) {

    private static final Pattern BASE = Pattern.compile("https?://[a-z0-9.-]+(?::(\\d{1,5}))?");

    public OAuthAddresses {
        require("plasurf.oauth.web-base-url", webBaseUrl);
        require("plasurf.oauth.callback-base-url", callbackBaseUrl);
    }

    private static void require(String name, String value) {
        Matcher matcher = BASE.matcher(value == null ? "" : value);
        if (!matcher.matches() || !isPort(matcher.group(1))) {
            throw new IllegalArgumentException(name + "은 스킴://호스트[:포트] 형식이어야 한다");
        }
    }

    private static boolean isPort(String port) {
        return port == null || (Integer.parseInt(port) >= 1 && Integer.parseInt(port) <= 65535);
    }
}
