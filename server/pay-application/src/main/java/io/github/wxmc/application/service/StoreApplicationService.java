package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.port.MerchantRepository;
import io.github.wxmc.application.port.StoreRepository;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.store.Store;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 门店用例（企划书 7.1 store 表、10.8 能力 5、13.7 门店业绩口径）。
 *
 * <p>这一层只做四件事，每件都在别处踩过坑：</p>
 * <ol>
 *   <li><b>数据范围前置校验</b>：所有以 {@code merchantId} 为入口的动作先
 *       {@link DataScope#requireMerchantAccess(long)}，越权统一 70002——
 *       而不是"先查出来再判断"，因为后者会把"门店是否存在"泄漏给无权用户（侧信道）；</li>
 *   <li><b>编码在商户内唯一</b>：库里有 {@code uk_store_code(merchant_id, store_code)}，
 *       这里先查一次是为了给出可读的 10001；绝不能只靠唯一索引——那样前端拿到的是 500；</li>
 *   <li><b>写库后必须回读</b>：仓储返回的主键要落在返回对象上，否则接口返回 {@code id=0}，
 *       前端点进门店详情就是 404（商户模块真实踩过一次的坑）；</li>
 *   <li><b>乐观锁失败必须显式报错</b>：{@code update} 返回 false 说明有人并发改过这一行，
 *       静默忽略等于把后写者的改动丢掉。</li>
 * </ol>
 *
 * <p><b>审计动作为什么复用 {@code MERCHANT_UPDATE}</b>：门店是商户主档的从属维度，
 * 企划书 13.5 的必审清单里按"商户与证书"归口。新增一个 {@code STORE_*} 枚举值会让
 * 已有的审计查询/告警规则（按 action 过滤）漏掉门店变更，代价大于收益；
 * 真正区分靠 {@code resourceType = "STORE"} 与 before/after 里的 {@code storeCode}。</p>
 */
public class StoreApplicationService {

    /** 审计资源类型：与 {@code MERCHANT}/{@code PAYMENT_ORDER} 同一命名习惯。 */
    private static final String RESOURCE_TYPE = "STORE";

    /** 单次列表上限：门店是"切换列表"而不是导出数据，200 条足够，避免一次拉全量。 */
    private static final int MAX_PAGE_SIZE = 200;

    private final StoreRepository stores;
    private final MerchantRepository merchants;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final Clock clock;

    public StoreApplicationService(StoreRepository stores, MerchantRepository merchants, AuditService audit,
                                   TransactionTemplate tx, Clock clock) {
        this.stores = Objects.requireNonNull(stores, "stores");
        this.merchants = Objects.requireNonNull(merchants, "merchants");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.tx = Objects.requireNonNull(tx, "tx");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 新建门店。
     *
     * <p>商户不存在时返回 20001 而不是"建出一个孤儿门店"：孤儿门店在下单时会解析不到
     * {@code sub_mchid}，而错误只会在第一笔真实支付时才暴露。</p>
     */
    public Store create(long merchantId, String storeCode, String storeName, DataScope scope,
                        AuditContext context) {
        scope.requireMerchantAccess(merchantId);
        Instant now = clock.instant();
        Store store = Store.create(merchantId, storeCode, storeName, now);
        return tx.execute(status -> {
            if (merchants.findById(merchantId).isEmpty()) {
                throw new DomainException(ErrorCodes.MERCHANT_NOT_FOUND, "商户不存在: " + merchantId);
            }
            stores.findByMerchantIdAndCode(merchantId, store.storeCode()).ifPresent(existing -> {
                throw new DomainException(ErrorCodes.PARAM_INVALID, "门店编码已存在: " + existing.storeCode());
            });
            long id = stores.insert(store);
            // 先回填主键（审计快照要用），再从库里回读——以库为准，不信任内存对象里的默认值。
            store.assignId(id);
            Store persisted = stores.findById(id)
                .orElseThrow(() -> new DomainException(ErrorCodes.NOT_FOUND, "门店写入后回读失败"));
            audit.success(context, AuditAction.MERCHANT_UPDATE, RESOURCE_TYPE, persisted.storeCode(),
                null, snapshot(persisted));
            return persisted;
        });
    }

    /** 改名（编码不可改）。 */
    public Store rename(long storeId, String storeName, DataScope scope, AuditContext context) {
        Instant now = clock.instant();
        return tx.execute(status -> apply(requireAccessible(storeId, scope), now,
            store -> store.rename(storeName, now), context));
    }

    /** 停用：不校验在途订单（见 {@link Store} 类注释），历史订单照常可查可退。 */
    public Store disable(long storeId, DataScope scope, AuditContext context) {
        Instant now = clock.instant();
        return tx.execute(status -> apply(requireAccessible(storeId, scope), now,
            store -> store.disable(now), context));
    }

    /** 启用。 */
    public Store enable(long storeId, DataScope scope, AuditContext context) {
        Instant now = clock.instant();
        return tx.execute(status -> apply(requireAccessible(storeId, scope), now,
            store -> store.enable(now), context));
    }

    /** 读单个门店（越权 70002、不存在 10006）。 */
    public Store get(long storeId, DataScope scope) {
        return requireAccessible(storeId, scope);
    }

    /**
     * 按商户列出门店。
     *
     * <p>数据范围校验用 {@code merchantId} 而不是"过滤结果集"：范围外直接 70002，
     * 不让调用方从"空列表"推断出"这个商户存在但你没权限"。</p>
     */
    /**
     * 门店字典：把调用方数据范围内的门店一次性取回（id → 名称/编码）。
     *
     * <p>{@link io.github.wxmc.domain.rbac.DataScopeType#ALL} 时 dataScope.merchantIds() 是空集合，
     * 因此必须先枚举"可用商户"再逐个取门店——直接遍历 scope.merchantIds() 会得到空结果，
     * 这是字典接口最容易被写错的地方。</p>
     *
     * @param limit 总条数上限；达到上限即截断并在返回值里显式标记
     */
    public StoreDictionary dict(DataScope scope, int limit) {
        int effective = Math.min(limit <= 0 ? MAX_PAGE_SIZE : limit, MAX_PAGE_SIZE);
        List<Long> merchantIds;
        if (scope.type() == io.github.wxmc.domain.rbac.DataScopeType.ALL) {
            // 注意：不能用 findAllActive()——新建商户默认是 PENDING，
            // 而"刚建好商户就去配门店"是最常见的操作顺序，字典必须能看到它。
            merchantIds = merchants.list(true, List.of(), MAX_PAGE_SIZE).stream()
                .map(Merchant::id).toList();
        } else {
            merchantIds = List.copyOf(scope.merchantIds());
        }
        List<Store> collected = new ArrayList<>();
        boolean truncated = false;
        for (Long id : merchantIds) {
            List<Store> page = this.stores.listByMerchant(id, true, effective - collected.size());
            collected.addAll(page);
            if (collected.size() >= effective) {
                truncated = true;
                break;
            }
        }
        return new StoreDictionary(List.copyOf(collected), truncated);
    }

    /**
     * 门店字典结果。
     *
     * @param truncated 是否因达到上限被截断（调用方应提示"请按商户筛选"）
     */
    public record StoreDictionary(List<Store> items, boolean truncated) {
    }

    public List<Store> list(long merchantId, boolean includeDisabled, int limit, DataScope scope) {
        scope.requireMerchantAccess(merchantId);
        int effective = Math.min(limit <= 0 ? MAX_PAGE_SIZE : limit, MAX_PAGE_SIZE);
        return stores.listByMerchant(merchantId, includeDisabled, effective);
    }

    /**
     * 执行一次状态/名称变更并落库 + 审计。
     *
     * <p>用 {@code version} 是否变化来判断"这次调用到底有没有产生变更"：
     * 领域方法对同名/同状态是幂等的（不递增版本），此时既不该写库（乐观锁的期望版本
     * 会指向"上一版"，必然更新失败），也不该写审计（否则连点两下"保存"会留下两条
     * "改了"的记录，而实际什么都没变）。</p>
     */
    private Store apply(Store store, Instant now, Consumer<Store> change, AuditContext context) {
        Map<String, Object> before = snapshot(store);
        int versionBefore = store.version();
        change.accept(store);
        if (store.version() == versionBefore) {
            return store;
        }
        if (!stores.update(store)) {
            throw new DomainException(ErrorCodes.IDEMPOTENCY_CONFLICT, "门店数据已被并发修改，请重试");
        }
        audit.success(context, AuditAction.MERCHANT_UPDATE, RESOURCE_TYPE, store.storeCode(),
            before, snapshot(store));
        return store;
    }

    private Store requireAccessible(long storeId, DataScope scope) {
        Store store = stores.findById(storeId)
            .orElseThrow(() -> new DomainException(ErrorCodes.NOT_FOUND, "门店不存在"));
        scope.requireMerchantAccess(store.merchantId());
        return store;
    }

    private Map<String, Object> snapshot(Store store) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("merchantId", store.merchantId());
        map.put("storeCode", store.storeCode());
        map.put("storeName", store.storeName());
        map.put("status", store.status().name());
        return map;
    }
}
