package io.github.wxmc.application.port;

import io.github.wxmc.domain.merchant.Merchant;
import java.util.List;
import java.util.Optional;

/**
 * 商户仓储端口。
 */
public interface MerchantRepository {

    /** @return 自增主键 */
    long insert(Merchant merchant);

    boolean update(Merchant merchant);

    Optional<Merchant> findById(long id);

    Optional<Merchant> findByMerchantNo(String merchantNo);

    Optional<Merchant> findByIdForUpdate(long id);

    List<Merchant> findByIds(List<Long> ids);

    /** 数据范围内的商户列表（分页由调用方限制数量）。 */
    List<Merchant> list(boolean allMerchants, List<Long> merchantIds, int limit);

    /** 所有可用商户（对账任务遍历）。 */
    List<Merchant> findAllActive();
}
