package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.StoreRepository;
import io.github.wxmc.domain.store.Store;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 内存门店仓储。
 *
 * <p>与 {@link FakeMerchantRepository} 同构：{@link Store} 是聚合根，状态变更走方法，
 * 所以这里存引用（"读出来 → 改 → update" 的语义与适配层一致）。
 * 唯一刻意多写的是"按编码排序 + 停用过滤"：用例层的列表断言依赖它，
 * 若 Fake 不实现这条语义，用例就测不到排序。</p>
 */
public final class FakeStoreRepository implements StoreRepository {

    private final Map<Long, Store> byId = new LinkedHashMap<>();
    private final CallLog log;
    private boolean updateResult = true;
    private long sequence;

    public FakeStoreRepository() {
        this(new CallLog());
    }

    public FakeStoreRepository(CallLog log) {
        this.log = log;
    }

    public FakeStoreRepository seed(Store... stores) {
        for (Store store : stores) {
            long id = store.id() != 0 ? store.id() : ++sequence;
            byId.put(id, store);
            sequence = Math.max(sequence, id);
        }
        return this;
    }

    @Override
    public long insert(Store store) {
        long id = store.id() != 0 ? store.id() : ++sequence;
        sequence = Math.max(sequence, id);
        byId.put(id, store);
        log.record("store.insert:" + store.storeCode());
        return id;
    }

    @Override
    public boolean update(Store store) {
        if (!updateResult) {
            log.record("store.update.rejected:" + store.storeCode());
            return false;
        }
        byId.put(store.id(), store);
        log.record("store.update:" + store.storeCode());
        return true;
    }

    @Override
    public Optional<Store> findById(long id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public Optional<Store> findByMerchantIdAndCode(long merchantId, String storeCode) {
        return byId.values().stream()
            .filter(store -> store.merchantId() == merchantId && store.storeCode().equals(storeCode))
            .findFirst();
    }

    @Override
    public List<Store> listByMerchant(long merchantId, boolean includeDisabled, int limit) {
        List<Store> result = new ArrayList<>(byId.values().stream()
            .filter(store -> store.merchantId() == merchantId)
            .filter(store -> includeDisabled || store.status().canAcceptOrder())
            .sorted(Comparator.comparing(Store::storeCode).thenComparingLong(Store::id))
            .toList());
        return result.size() <= limit ? List.copyOf(result) : List.copyOf(result.subList(0, Math.max(limit, 0)));
    }

    /** 模拟乐观锁失败（另一个事务先改了同一行）。 */
    public void updateReturns(boolean result) {
        this.updateResult = result;
    }

    public int size() {
        return byId.size();
    }

    public CallLog log() {
        return log;
    }
}
