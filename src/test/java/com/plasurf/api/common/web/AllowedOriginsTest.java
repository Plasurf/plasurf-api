package com.plasurf.api.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.support.LogCheck;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * 기준: plasurf-docs infrastructure/deployment.md "쿠키와 요청 출처 검증"
 * (Origin의 스킴, 호스트, 포트를 허용 값과 정확히 비교하고, 없거나 다르면 403)
 */
@DisplayName("허용 출처")
class AllowedOriginsTest {

    private final AllowedOrigins origins = new AllowedOrigins(List.of("https://plasurf.com"));

    @Test
    @DisplayName("허용 출처와 같으면 통과한다")
    void acceptsExactOrigin() {
        origins.verify("https://plasurf.com");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
        "http://plasurf.com", "https://plasurf.com:8443", "https://www.plasurf.com",
        "https://plasurf.com/", "HTTPS://PLASURF.COM", "null"
    })
    @DisplayName("없거나 스킴, 호스트, 포트 중 하나라도 다르면 403 FORBIDDEN")
    void rejectsOtherOrigins(String origin) {
        assertThatThrownBy(() -> origins.verify(origin))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("FORBIDDEN"));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("거절한 Origin은 출처 형식일 때만 값을 로그에 남기고, 아니면 길이만 남긴다")
    void logsOnlyWellFormedOrigin(CapturedOutput output) {
        assertThatThrownBy(() -> origins.verify("https://evil.example")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> origins.verify("https://evil.example/?email=leak@example.com")).isInstanceOf(ApiException.class);

        LogCheck.all(output)
                .has("origin=https://evil.example")
                .lacks("이메일", "leak@example.com")
                .has("형식이 아닌 Origin(길이 44)");
    }

    @Test
    @DisplayName("설정이 비어 있으면 모든 출처를 거절한다")
    void rejectsAllWhenEmpty() {
        AllowedOrigins none = new AllowedOrigins(null);

        assertThat(none.values()).isEmpty();
        assertThatThrownBy(() -> none.verify("https://plasurf.com")).isInstanceOf(ApiException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "https://*.plasurf.com", "https://plasurf.com/", "plasurf.com"})
    @DisplayName("와일드카드나 출처 형식이 아닌 값은 설정할 수 없다")
    void rejectsInvalidConfiguration(String value) {
        assertThatThrownBy(() -> new AllowedOrigins(List.of(value))).isInstanceOf(IllegalArgumentException.class);
    }
}
