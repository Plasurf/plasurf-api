package com.plasurf.api.mediaprocessor;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** 잘못된 설정이면 알림을 받고 나서가 아니라 시작할 때 실패한다. 근거: plasurf-docs design/data-lifecycle.md "업로드와 변환"(처리 1회 최대 60초) */
@DisplayName("이미지 처리 설정")
class ProcessorSettingsTest {

    @ParameterizedTest
    @CsvSource({"'', media", "uploads, ''", "' ', media", "gs://uploads, media", "uploads, media/members"})
    @DisplayName("버킷 이름이 비었거나 이름이 아니면 시작하지 않는다")
    void rejectsBucket(String uploads, String media) {
        assertThatThrownBy(() -> service(uploads, media, Duration.ofSeconds(60)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("bucket");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT61S", "PT-1S"})
    @DisplayName("처리 시간은 60초에서 줄일 수만 있다")
    void rejectsTimeLimit(Duration limit) {
        assertThatThrownBy(() -> service("uploads", "media", limit))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("time-limit");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT60S", "PT1S"})
    @DisplayName("60초 이하의 처리 시간은 받는다")
    void acceptsTimeLimit(Duration limit) {
        assertThatCode(() -> service("uploads", "media", limit)).doesNotThrowAnyException();
    }

    private static ImageProcessingService service(String uploads, String media, Duration limit) {
        return new ImageProcessingService(null, null, null, null, null, null, null, uploads, media, limit, null);
    }
}
