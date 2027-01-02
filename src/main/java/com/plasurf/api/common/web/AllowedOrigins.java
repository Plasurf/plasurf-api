package com.plasurf.api.common.web;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 회원 웹의 허용 출처. Origin 검증과 CORS가 이 값 하나를 같이 쓴다. 두 곳에 따로 두면 어긋날 수 있다.
 *
 * 근거: plasurf-docs infrastructure/deployment.md "쿠키와 요청 출처 검증"(스킴, 호스트, 포트를 정확히 비교),
 *       "회원 API의 CORS와 쿠키"(허용 출처를 정확히 지정)
 * 주의: 비어 있으면 출처 검증이 필요한 요청을 모두 거절한다. 운영 값은 application-api.yml에 있다.
 */
@ConfigurationProperties("plasurf")
public class AllowedOrigins {

    private static final Logger log = LoggerFactory.getLogger(AllowedOrigins.class);

    /** 브라우저가 보내는 Origin 형식: 스킴://호스트[:포트]. 경로, 끝의 /, 와일드카드는 받지 않는다. */
    private static final Pattern ORIGIN = Pattern.compile("https?://[a-z0-9.-]+(:\\d{1,5})?");

    private final List<String> values;

    public AllowedOrigins(List<String> allowedOrigins) {
        this.values = List.copyOf(Objects.requireNonNullElse(allowedOrigins, List.of()));
        for (String value : values) {
            if (!ORIGIN.matcher(value).matches()) {
                throw new IllegalArgumentException("plasurf.allowed-origins는 스킴://호스트[:포트] 형식이어야 한다: " + value);
            }
        }
    }

    public List<String> values() {
        return values;
    }

    /** 출처 검증이 필요한 요청(가입, 로그인, OAuth 시작, 쿠키로 인증하는 상태 변경)에서 부른다. */
    public void verify(String origin) {
        if (origin == null || !values.contains(origin)) {
            log.warn("허용하지 않은 요청 출처를 거절했다: origin={}", forLog(origin));
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
    }

    /**
     * 거절한 Origin을 로그에 남길 형태로 바꾼다. 출처 형식(스킴://호스트[:포트])일 때만 값을 그대로 쓴다.
     * 이유: Origin 헤더에는 무엇이든 담을 수 있다. 경로, 쿼리, 사용자 정보(user:pw@)에 이메일이나 비밀이 들어오면
     *       그대로 로그에 남는다 (docs/code-guide.md "9. 로그"). 형식에 맞는 값에는 제어 문자도 없다.
     */
    public static String forLog(String origin) {
        if (origin == null) {
            return "없음";
        }
        if (ORIGIN.matcher(origin).matches()) {
            return origin;
        }
        return "형식이 아닌 Origin(길이 " + origin.codePointCount(0, origin.length()) + ")";
    }
}
