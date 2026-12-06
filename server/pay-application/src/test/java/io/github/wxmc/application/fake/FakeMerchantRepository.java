package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.MerchantRepository;
import io.github.wxmc.domain.merchant.Merchant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 内存商户仓储。{@link Merchant} 是聚合根（状态变更走方法），因此这里存引用，
 * 与适配层的"读出来 → 改 → update"语义一致。
 */
public final class FakeMerchantRepository implements MerchantRepository {

    private final Map<Long, Merchant> byId = new LinkedHashMap<>();
    private final Map<String, Long> idByMerchantNo = new LinkedHashMap<>();
    private final CallLog log;
    private boolean updateResult = true;
    private long sequence;

    public FakeMerchantRepository() {
        this(new CallLog());
    }

    public FakeMerchantRepository(CallLog log) {
        this.log = log;
    }

    public FakeMerchantRepository seed(Merchant... merchants) {
        for (Merchant merchant : merchants) {
            byId.put(merchant.id(), merchant);
            idByMerchantNo.put(merchant.merchantNo(), merchant.id());
            sequence = Math.max(sequence, merchant.id());
        }
        return this;
    }

    @Override
    public long insert(Merchant merchant) {
        long id = merchant.id() != 0 ? merchant.id() : ++sequence;
        sequence = Math.max(sequence, id);
        byId.put(id, merchant);
        idByMerchantNo.put(merchant.merchantNo(), id);
        log.record("merchant.insert:" + merchant.merchantNo());
        return id;
    }

    @Override
    public boolean update(Merchant merchant) {
        if (!updateResult) {
            log.record("merchant.update.rejected:" + merchant.merchantNo());
            return false;
        }
        byId.put(merchant.id(), merchant);
        log.record("merchant.update:" + merchant.merchantNo());
        return true;
    }

    @Override
    public Optional<Merchant> findById(long id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public Optional<Merchant> findByMerchantNo(String merchantNo) {
        Long id = idByMerchantNo.get(merchantNo);
        return id == null ? Optional.empty() : findById(id);
    }

    @Override
    public Optional<Merchant> findByIdForUpdate(long id) {
        log.record("merchant.findForUpdate:" + id);
        return findById(id);
    }

    @Override
    public List<Merchant> findByIds(List<Long> ids) {
        return ids.stream().map(byId::get).filter(java.util.Objects::nonNull).toList();
    }

    @Override
    public List<Merchant> list(boolean allMerchants, List<Long> merchantIds, int limit) {
        return byId.values().stream()
            .filter(merchant -> allMerchants || merchantIds.contains(merchant.id()))
            .limit(limit)
            .toList();
    }

    @Override
    public List<Merchant> findAllActive() {
        return List.copyOf(byId.values());
    }

    public void updateReturns(boolean result) {
        this.updateResult = result;
    }

    public CallLog log() {
        return log;
    }
}
