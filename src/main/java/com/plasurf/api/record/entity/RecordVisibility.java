package com.plasurf.api.record.entity;

import java.util.Arrays;
import java.util.Optional;

/**
 * 장소 기록(저장 사실과 대표 리뷰)의 공개 범위. 근거: plasurf-docs design/data-model.md profile_places.visibility,
 *       design/api/places-and-records.md "장소 기록과 대표 리뷰 응답 형식"(public, closeFriends, private)
 */
public enum RecordVisibility {
    PUBLIC("public"),
    CLOSE_FRIENDS("closeFriends"),
    PRIVATE("private");

    private final String code;

    RecordVisibility(String code) {
        this.code = code;
    }

    /** API 값 */
    public String code() {
        return code;
    }

    /** DB 값(profile_places.visibility)은 enum 이름과 같다. */
    public String dbValue() {
        return name();
    }

    /** @return API 값과 대소문자까지 같을 때만 값이 있다 */
    public static Optional<RecordVisibility> ofCode(String code) {
        return Arrays.stream(values()).filter(visibility -> visibility.code.equals(code)).findFirst();
    }

    /** @throws IllegalStateException 스키마 CHECK 밖의 값 */
    public static RecordVisibility ofDbValue(String value) {
        return Arrays.stream(values()).filter(visibility -> visibility.name().equals(value)).findFirst()
                .orElseThrow(() -> new IllegalStateException("알 수 없는 기록 공개 범위"));
    }
}
