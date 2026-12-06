package io.github.wxmc.domain.rbac;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.util.Collections;
import java.util.Set;

/**
 * 数据权限的具体取值。
 *
 * <p>设计要点：{@link DataScopeType#ALL} 与"空集合"是两种完全不同的含义——
 * 前者全可见，后者一个都不可见。把两者混成"null 表示全部"是越权漏洞的经典来源。</p>
 */
public final class DataScope {

    private final DataScopeType type;
    private final Set<Long> merchantIds;
    private final Set<Long> storeIds;

    private DataScope(DataScopeType type, Set<Long> merchantIds, Set<Long> storeIds) {
        this.type = type;
        this.merchantIds = merchantIds;
        this.storeIds = storeIds;
    }

    public static DataScope all() {
        return new DataScope(DataScopeType.ALL, Set.of(), Set.of());
    }

    public static DataScope none() {
        return new DataScope(DataScopeType.MERCHANT, Set.of(), Set.of());
    }

    public static DataScope ofMerchants(Set<Long> merchantIds) {
        return new DataScope(DataScopeType.MERCHANT, Set.copyOf(merchantIds), Set.of());
    }

    public static DataScope ofStores(Set<Long> storeIds) {
        return new DataScope(DataScopeType.STORE, Set.of(), Set.copyOf(storeIds));
    }

    /** 合并多个角色的范围（取并集；任一角色为 ALL 则整体 ALL）。 */
    public static DataScope union(java.util.Collection<DataScope> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return none();
        }
        boolean all = false;
        Set<Long> merchants = new java.util.HashSet<>();
        Set<Long> stores = new java.util.HashSet<>();
        for (DataScope scope : scopes) {
            if (scope.type == DataScopeType.ALL) {
                all = true;
                break;
            }
            merchants.addAll(scope.merchantIds);
            stores.addAll(scope.storeIds);
        }
        if (all) {
            return all();
        }
        if (!stores.isEmpty()) {
            return new DataScope(DataScopeType.STORE, Set.copyOf(merchants), Set.copyOf(stores));
        }
        return new DataScope(DataScopeType.MERCHANT, Set.copyOf(merchants), Set.of());
    }

    public boolean allowsMerchant(long merchantId) {
        return switch (type) {
            case ALL -> true;
            case MERCHANT -> merchantIds.contains(merchantId);
            case STORE -> storeIds.contains(merchantId);
        };
    }

    /**
     * 门店维度过滤。门店为空（如"平台级订单"）时按商户维度判定。
     */
    public boolean allowsStore(Long storeId) {
        if (type == DataScopeType.ALL) {
            return true;
        }
        if (storeId == null) {
            return type == DataScopeType.MERCHANT && !merchantIds.isEmpty();
        }
        return storeIds.contains(storeId);
    }

    /** 越权时统一抛 70002（不带出被访问对象的归属，避免侧信道）。 */
    public void requireMerchantAccess(long merchantId) {
        if (!allowsMerchant(merchantId)) {
            throw new DomainException(ErrorCodes.DATA_SCOPE_DENIED, "无权访问该商户数据");
        }
    }

    public boolean isEmpty() {
        return type != DataScopeType.ALL && merchantIds.isEmpty() && storeIds.isEmpty();
    }

    public DataScopeType type() {
        return type;
    }

    public Set<Long> merchantIds() {
        return Collections.unmodifiableSet(merchantIds);
    }

    public Set<Long> storeIds() {
        return Collections.unmodifiableSet(storeIds);
    }
}
