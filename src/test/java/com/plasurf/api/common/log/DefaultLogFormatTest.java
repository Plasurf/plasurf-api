package com.plasurf.api.common.log;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

@DisplayName("기본 로그 형식")
class DefaultLogFormatTest {

    private static final String KEY = "logging.structured.format.console";

    @Test
    @DisplayName("공통 설정의 기본값이 JSON 형식이라 설정이 빠진 환경도 JSON이다")
    void defaultsToJson() throws IOException {
        Object value = property("application.yml");

        assertThat(value).hasToString(CloudLoggingFormatter.class.getName());
    }

    @ParameterizedTest
    @ValueSource(strings = {"application-api.yml", "application-mediaprocessor.yml"})
    @DisplayName("프로필 설정은 형식을 바꾸지 않는다")
    void profilesKeepDefault(String file) throws IOException {
        Object value = property(file);

        assertThat(value).isNull();
    }

    private Object property(String file) throws IOException {
        return new YamlPropertySourceLoader().load(file, new ClassPathResource(file)).getFirst().getProperty(KEY);
    }
}
