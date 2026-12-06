package io.github.wxmc.application.port;

import io.github.wxmc.domain.merchant.MerchantCert;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 商户证书仓储端口。
 */
public interface MerchantCertRepository {

    /** @return 自增主键 */
    long insert(MerchantCert cert);

    boolean update(MerchantCert cert);

    Optional<MerchantCert> findById(long id);

    /** 当前用于签名的证书（每商户至多一张 ACTIVE）。 */
    Optional<MerchantCert> findActiveByMerchant(long merchantId);

    List<MerchantCert> listByMerchant(long merchantId, boolean includeRetired);

    /** 到期提醒扫描：剩余有效期在窗口内的证书。 */
    List<MerchantCert> findExpiringBefore(Instant deadline);

    /** 轮换并存期已结束的证书（定时退役）。 */
    List<MerchantCert> findRotatingBefore(Instant deadline);
}
