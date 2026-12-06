package io.github.wxmc.application.port;

import io.github.wxmc.domain.store.Store;
import java.util.List;
import java.util.Optional;

/**
 * 门店仓储端口。
 *
 * <p>刻意<b>没有</b> {@code delete} 与 {@code findAll}：门店只会被停用（见
 * {@link io.github.wxmc.domain.store.StoreStatus}），而"全量门店"在多商户部署下是一次全表扫描，
 * 唯一合法的入口是"按商户列出"（数据范围校验也在那一侧完成）。</p>
 */
public interface StoreRepository {

    Optional<Store> findById(long id);

    /** 门店编码在<b>商户内</b>唯一（{@code uk_store_code(merchant_id, store_code)}），跨商户可复用。 */
    Optional<Store> findByMerchantIdAndCode(long merchantId, String storeCode);

    /**
     * 按商户列出门店（按门店编码升序，结果稳定，便于前端做切换列表）。
     *
     * @param includeDisabled 是否包含已停用门店；小程序端传 {@code false}，
     *                        管理端传 {@code true}（要看得到才能重新启用）
     * @param limit           上限由调用方限制（端口不做分页，避免两端口径不一致）
     */
    List<Store> listByMerchant(long merchantId, boolean includeDisabled, int limit);

    /** @return 自增主键 */
    long insert(Store store);

    /** 乐观锁更新：{@code WHERE id = ? AND version = 领域version - 1}，未命中返回 false。 */
    boolean update(Store store);
}
