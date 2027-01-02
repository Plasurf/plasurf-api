package com.plasurf.api.place.entity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/api/places-and-records.md "장소 분류와 저장 아이콘 조회" */
@DisplayName("저장 아이콘")
class SavedPlaceIconTest {

    @Test
    @DisplayName("선택지는 coffee, heart, star, flag 순서다")
    void order() {
        assertThat(Arrays.stream(SavedPlaceIcon.values()).map(SavedPlaceIcon::code)).containsExactly("coffee", "heart", "star", "flag");
    }

    @Test
    @DisplayName("코드는 대소문자까지 같을 때만 찾는다")
    void ofCode() {
        assertThat(SavedPlaceIcon.ofCode("heart")).contains(SavedPlaceIcon.HEART);
        assertThat(SavedPlaceIcon.ofCode("Heart")).isEmpty();
        assertThat(SavedPlaceIcon.ofCode("pin")).isEmpty();
        assertThat(SavedPlaceIcon.ofCode(null)).isEmpty();
    }
}
