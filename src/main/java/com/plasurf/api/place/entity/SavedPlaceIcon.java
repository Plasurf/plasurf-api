package com.plasurf.api.place.entity;

import java.util.Arrays;
import java.util.Optional;

/**
 * 저장한 장소에 고를 수 있는 아이콘. 선언 순서가 화면에 보여 줄 순서다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소 분류와 저장 아이콘 조회"(이 순서의 coffee, heart, star, flag.
 *       savedPlaceIconCode로 지정할 수 있는 값도 이 목록이다)
 *
 * 선택지 조회와 기록 변경의 savedPlaceIconCode 검사가 이 enum 하나를 쓴다. 기록(record)이 아니라 장소(place)에 두는 이유:
 * record가 장소 요약을 쓰려고 place에 의존하므로, place의 선택지 조회가 record를 보면 패키지 순환이 생긴다(ArchitectureTest).
 */
public enum SavedPlaceIcon {
    COFFEE("coffee", "커피"),
    HEART("heart", "하트"),
    STAR("star", "별"),
    FLAG("flag", "깃발");

    private final String code;
    private final String label;

    SavedPlaceIcon(String code, String label) {
        this.code = code;
        this.label = label;
    }

    /** API와 profile_places.saved_icon_code에 쓰는 값 */
    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    /** @return 정한 코드와 대소문자까지 같을 때만 값이 있다 */
    public static Optional<SavedPlaceIcon> ofCode(String code) {
        return Arrays.stream(values()).filter(icon -> icon.code.equals(code)).findFirst();
    }
}
