package io.github.wxmc.application.port;

import java.time.Instant;
import java.util.Optional;

/**
 * 小程序用户仓储端口（{@code mp_user} 表）。
 *
 * <p>唯一性锚点是 {@code (appid, openid)} 联合唯一索引：
 * <b>同一个用户在不同小程序里的 openid 完全不同</b>，把 openid 当全局唯一
 * 会造成用户串号、订单归属错（企划书 10.2 / 10.7）。</p>
 */
public interface MpUserRepository {

    Optional<MpUser> findByAppIdAndOpenId(String appId, String openid);

    Optional<MpUser> findById(long id);

    /**
     * 幂等写入（存在则更新 unionid/businessId/归属，不存在则插入）。
     *
     * @return 主键
     */
    long upsert(MpUser user);

    /**
     * 小程序用户。
     *
     * @param unionid    跨应用识别标识（所有小程序绑定同一开放平台时才有）
     * @param businessId 本系统内的业务身份（如"会员-1234"），登录接口返回给前端而不是裸 openid
     */
    record MpUser(
        long id,
        String tenantId,
        String appId,
        String openid,
        String unionid,
        String businessId,
        Long merchantId,
        Long storeId,
        Instant createdAt,
        Instant updatedAt
    ) {
    }
}
