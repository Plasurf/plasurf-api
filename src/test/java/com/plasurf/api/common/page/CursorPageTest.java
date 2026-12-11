package com.plasurf.api.common.page;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/api/README.md "페이지 조회" (결과가 없으면 items: [], 다음 페이지가 없으면 nextCursor: null) */
@DisplayName("커서 페이지")
class CursorPageTest {

    private static final PageLimit TWO = new PageLimit(2);

    @Test
    @DisplayName("읽은 건이 없으면 빈 목록과 null 커서다")
    void empty() {
        CursorPage<String> page = CursorPage.of(List.of(), TWO, last -> "after:" + last);

        assertThat(page.items()).isEmpty();
        assertThat(page.nextCursor()).isNull();
    }

    @Test
    @DisplayName("limit과 같은 수만큼 읽었으면 다음 페이지가 없다")
    void exactlyLimit() {
        CursorPage<String> page = CursorPage.of(List.of("a", "b"), TWO, last -> "after:" + last);

        assertThat(page.items()).containsExactly("a", "b");
        assertThat(page.nextCursor()).isNull();
    }

    @Test
    @DisplayName("한 건 더 읽혔으면 limit건만 담고 마지막으로 담은 항목 다음을 가리키는 커서를 준다")
    void oneMore() {
        CursorPage<String> page = CursorPage.of(List.of("a", "b", "c"), TWO, last -> "after:" + last);

        assertThat(page.items()).containsExactly("a", "b");
        assertThat(page.nextCursor()).isEqualTo("after:b");
    }

    @Test
    @DisplayName("map은 항목만 바꾸고 커서는 그대로 둔다")
    void mapKeepsCursor() {
        CursorPage<Integer> page = CursorPage.of(List.of("a", "bb", "ccc"), TWO, last -> "after:" + last).map(String::length);

        assertThat(page.items()).containsExactly(1, 2);
        assertThat(page.nextCursor()).isEqualTo("after:bb");
    }
}
