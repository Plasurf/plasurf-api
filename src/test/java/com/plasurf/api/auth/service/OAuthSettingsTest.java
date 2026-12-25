package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.support.LogCheck;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** 소셜 인증 설정. 기본값이 적용되는 것은 OAuthStartTest가 콜백 주소로 확인한다. */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("소셜 인증 설정")
class OAuthSettingsTest {

    @ParameterizedTest
    @ValueSource(strings = {"", "plasurf.com", "https://plasurf.com/", "https://plasurf.com/app", "https://plasurf.com?a=1",
        "https://user@plasurf.com", "ftp://plasurf.com", "https://*.plasurf.com"})
    @DisplayName("주소 둘은 스킴://호스트[:포트]가 아니면 만들 수 없다")
    void rejectsMalformedAddress(String value) {
        assertThatThrownBy(() -> new OAuthAddresses(value, "https://api.plasurf.com")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OAuthAddresses("https://plasurf.com", value)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("구현이 하나도 없어도 만들어지고 공급자마다 WARN을 한 번 남긴다")
    void warnsMissingProviders(CapturedOutput output) {
        LogCheck log = LogCheck.fromNow(output);

        OAuthClients clients = new OAuthClients(List.of());

        assertThat(clients).isNotNull();
        for (String provider : List.of("kakao", "naver", "google")) {
            log.hasLines(1, "WARN", "provider=" + provider);
        }
    }
}
