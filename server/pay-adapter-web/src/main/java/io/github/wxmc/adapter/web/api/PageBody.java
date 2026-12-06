package io.github.wxmc.adapter.web.api;

import io.github.wxmc.application.port.CursorPage;
import java.util.List;
import java.util.function.Function;

/**
 * 分页响应体：{@code {items, nextCursor}}（游标分页，禁止大偏移）。
 */
public record PageBody<T>(List<T> items, String nextCursor) {

    public static <S, T> PageBody<T> of(CursorPage<S> page, Function<S, T> mapper) {
        return new PageBody<>(page.items().stream().map(mapper).toList(), page.nextCursor());
    }

    public static <T> PageBody<T> of(List<T> items) {
        return new PageBody<>(items, null);
    }

    /** 元素类型已匹配时直接用游标页。 */
    public static <T> PageBody<T> of(CursorPage<T> page) {
        return new PageBody<>(page.items(), page.nextCursor());
    }
}
