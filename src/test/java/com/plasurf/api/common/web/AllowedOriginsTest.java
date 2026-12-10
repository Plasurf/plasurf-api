package com.plasurf.api.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.error.ApiException;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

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
