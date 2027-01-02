package com.plasurf.api.common.page;

import java.util.List;
import java.util.function.Function;

/**
 * 커서 페이지 한 장. 근거: plasurf-docs design/api/README.md "페이지 조회" ({ items, nextCursor }, 다음 페이지가 없으면 null)
 *
 * 쓰는 순서: CursorCodec.decode로 이전 키를 얻고, 그 키 다음부터 PageLimit.fetchSize()건을 읽어 of에 넘긴다.
 * 한 건 더 읽어 다음 페이지가 있는지 안다. 따로 세지 않는 이유: 마지막 페이지에서 빈 다음 페이지를 한 번 더 부르지 않게 한다.
 *
 * @param nextCursor 다음 페이지가 없으면 null
 */
public record CursorPage<T>(List<T> items, String nextCursor) {

    /**
     * @param fetched 정렬 순서대로 읽은 최대 limit + 1건
     * @param cursorAfter 이 페이지 마지막 항목 다음을 가리키는 커서를 만든다(보통 codec.encode(scope, 항목의 정렬 키))
     */
    public static <T> CursorPage<T> of(List<T> fetched, PageLimit limit, Function<T, String> cursorAfter) {
        if (fetched.size() <= limit.value()) {
            return new CursorPage<>(List.copyOf(fetched), null);
        }
        List<T> items = List.copyOf(fetched.subList(0, limit.value()));
        return new CursorPage<>(items, cursorAfter.apply(items.getLast()));
    }

    public <R> CursorPage<R> map(Function<T, R> mapper) {
        return new CursorPage<>(items.stream().map(mapper).toList(), nextCursor);
    }
}
