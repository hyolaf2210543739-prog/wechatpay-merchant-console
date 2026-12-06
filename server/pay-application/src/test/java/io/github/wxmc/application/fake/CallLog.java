package io.github.wxmc.application.fake;

import java.util.ArrayList;
import java.util.List;

/**
 * 跨 Fake 共享的调用顺序记录。
 *
 * <p>"先本地落单再调渠道""先关渠道再关本地"这类顺序不变式，只能靠记录真实调用次序来守，
 * 断言"没抛异常"是守不住的（企划书 5.3 第 3 条、13.4 四道闸）。</p>
 */
public final class CallLog {

    private final List<String> entries = new ArrayList<>();

    public void record(String entry) {
        entries.add(entry);
    }

    public List<String> entries() {
        return List.copyOf(entries);
    }

    public void clear() {
        entries.clear();
    }

    public int firstIndex(String prefix) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }

    /** {@code true} 表示 {@code first} 前缀的调用确实发生在 {@code second} 前缀的调用之前。 */
    public boolean happenedBefore(String first, String second) {
        int firstIndex = firstIndex(first);
        int secondIndex = firstIndex(second);
        return firstIndex >= 0 && secondIndex >= 0 && firstIndex < secondIndex;
    }

    public long count(String prefix) {
        return entries.stream().filter(entry -> entry.startsWith(prefix)).count();
    }
}
