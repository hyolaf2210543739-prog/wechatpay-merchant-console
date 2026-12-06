package io.github.wxmc.adapter.persistence.support;

import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.LongFunction;
import java.util.function.ToLongFunction;

/**
 * 基于 keyset（{@code id > ?} + {@code ORDER BY id LIMIT n}）的批量流式迭代器。
 *
 * <p><b>为什么不直接用 JDBC 游标（{@code fetchSize} + 未消费的 ResultSet）</b>：
 * 端口方法签名是 {@code Iterator<T>}，调用方可以随时停止遍历，却没有关闭游标的入口。
 * 真正的服务器端游标一旦被提前放弃，就会留下悬挂的连接与未关闭的 {@code ResultSet}，
 * 在 HikariCP 上表现为"连接池偶发耗尽"——这类问题在压测里才暴露，线上极难定位。
 *
 * <p>所以这里用"分页取批 + 逐批入内存"的方式：内存上界是一个 {@code batchSize}
 * （默认 500 行的快照对象，量级远小于全表的百万行），连接在每批取完即归还，
 * 迭代器被放弃也只是某个批次对象被 GC——既满足"永不 load 全表到内存"（企划书 12.4），
 * 又不会泄漏任何资源。</p>
 *
 * <p>代价：遍历过程中若新数据插入到已翻过的区间之后，后续批次可能包含它们（读放大）；
 * 对账场景接受这一点，因为对账按 {@code bill_date} 单日窗口取数，窗口本身是封闭的。</p>
 *
 * @param <T> 快照类型
 */
public final class KeysetBatchIterator<T> implements Iterator<T> {

    /** 默认批大小：500 行快照约占几十 KB，兼顾往返次数与内存占用。 */
    public static final int DEFAULT_BATCH_SIZE = 500;

    private final int batchSize;
    private final ToLongFunction<T> idExtractor;
    private final LongFunction<List<T>> fetchAfter;

    private Iterator<T> currentBatch = List.<T>of().iterator();
    private long lastId;
    private boolean exhausted;

    /**
     * @param startAfterId 从该主键之后开始（不含），首屏传 0
     * @param idExtractor  从行对象取主键，用于推进游标
     * @param fetchAfter   取"主键大于入参"的一批数据，最多返回 {@code batchSize} 条
     */
    public KeysetBatchIterator(long startAfterId, int batchSize, ToLongFunction<T> idExtractor,
                               LongFunction<List<T>> fetchAfter) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize 必须为正数");
        }
        this.lastId = startAfterId;
        this.batchSize = batchSize;
        this.idExtractor = idExtractor;
        this.fetchAfter = fetchAfter;
    }

    @Override
    public boolean hasNext() {
        while (!currentBatch.hasNext() && !exhausted) {
            loadNextBatch();
        }
        return currentBatch.hasNext();
    }

    @Override
    public T next() {
        if (!hasNext()) {
            throw new NoSuchElementException("对账快照已遍历完毕");
        }
        return currentBatch.next();
    }

    private void loadNextBatch() {
        List<T> rows = fetchAfter.apply(lastId);
        if (rows.isEmpty()) {
            exhausted = true;
            return;
        }
        // 不足一批即认为到底：少一次必然返回空集的往返查询
        if (rows.size() < batchSize) {
            exhausted = true;
        }
        lastId = idExtractor.applyAsLong(rows.get(rows.size() - 1));
        currentBatch = rows.iterator();
    }
}
