package com.plasurf.api.record.entity;

import java.util.Arrays;
import java.util.Optional;

/**
 * 내 장소 기록 목록의 조회 범위(view). 근거: plasurf-docs design/api/places-and-records.md "내 장소 기록 목록 조회"
 *
 * - SAVED: 지금 저장한 장소(saved_at 있음). 저장 시각 내림차순.
 * - RECORDED: 메모, 방문 상태, 대표 리뷰 중 하나라도 있는 장소. 기록 수정 시각(updated_at) 내림차순.
 * - ALL: 두 집합의 합. 기록 수정 시각 내림차순. 기록이 (프로필, 장소)마다 한 행이라(data-model profile_places 고유 조건) 장소마다 한 번 나온다.
 * 같은 시각이면 모두 장소 ID 내림차순이다.
 */
public enum RecordView {
    SAVED("saved"),
    RECORDED("recorded"),
    ALL("all");

    private final String code;

    RecordView(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    /** 저장 시각 순서인가. 아니면 기록 수정 시각 순서다. */
    public boolean ordersBySavedAt() {
        return this == SAVED;
    }

    /** @return 쿼리 값과 대소문자까지 같을 때만 값이 있다 */
    public static Optional<RecordView> ofCode(String code) {
        return Arrays.stream(values()).filter(view -> view.code.equals(code)).findFirst();
    }
}
