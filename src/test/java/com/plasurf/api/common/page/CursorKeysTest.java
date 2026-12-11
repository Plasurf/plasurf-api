package com.plasurf.api.common.page;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 범위의 근거는 CursorKeys 주석(PR #51 리뷰: 범위 밖 시각이 500) */
@DisplayName("커서 정렬 키의 시각 범위")
class CursorKeysTest {

    @Test
    @DisplayName("0001년 처음과 9999년 끝은 받는다")
    void acceptsEdges() {
        assertThatCode(() -> CursorKeys.requireStorable(Instant.parse("0001-01-01T00:00:00Z"))).doesNotThrowAnyException();
        assertThatCode(() -> CursorKeys.requireStorable(Instant.parse("9999-12-31T23:59:59.999999999Z"))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("범위 바로 밖과 Instant의 양 끝은 IllegalArgumentException")
    void rejectsOutside() {
        for (Instant time : new Instant[] {CursorKeys.MIN_TIME.minusNanos(1), CursorKeys.MAX_TIME.plusNanos(1), Instant.MIN, Instant.MAX}) {
            assertThatThrownBy(() -> CursorKeys.requireStorable(time)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
