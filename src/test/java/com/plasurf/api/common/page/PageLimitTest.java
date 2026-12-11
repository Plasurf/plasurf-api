package com.plasurf.api.common.page;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.error.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 기준: plasurf-docs design/api/README.md "페이지 조회" (1~100의 정수, 기본 20, 아니면 400 VALIDATION_FAILED) */
@DisplayName("페이지 크기")
class PageLimitTest {

    @Test
    @DisplayName("없으면 20이다")
    void defaultsTo20() {
        PageLimit limit = PageLimit.parse(null);

        assertThat(limit.value()).isEqualTo(20);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "100"})
    @DisplayName("경계값 1과 100은 받는다")
    void acceptsBounds(String raw) {
        PageLimit limit = PageLimit.parse(raw);

        assertThat(limit.value()).isEqualTo(Integer.parseInt(raw));
        assertThat(limit.fetchSize()).isEqualTo(limit.value() + 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "101", "-1", "abc", "1.5", "", " 1", "1,2", "99999999999"})
    @DisplayName("범위 밖이거나 정수가 아니면 400 VALIDATION_FAILED")
    void rejectsInvalid(String raw) {
        assertThatThrownBy(() -> PageLimit.parse(raw))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
    }
}
