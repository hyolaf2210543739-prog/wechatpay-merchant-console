package io.github.wxmc.application.port;

import java.util.List;

/**
 * 游标分页结果（企划书 8：禁止大偏移 {@code offset}）。
 *
 * @param items      当前页
 * @param nextCursor 下一页游标，{@code null} 表示已到末尾
 */
public record CursorPage<T>(List<T> items, String nextCursor) {

    public static <T> CursorPage<T> empty() {
        return new CursorPage<>(List.of(), null);
    }

    public boolean hasMore() {
        return nextCursor != null;
    }
}
