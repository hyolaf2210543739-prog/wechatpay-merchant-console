package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.JsapiPayParamsPort;
import io.github.wxmc.application.port.MiniProgramSessionPort;
import io.github.wxmc.application.port.MpSessionTokenPort;
import io.github.wxmc.application.port.MpUserRepository;
import io.github.wxmc.application.port.NotifyUrlProvider;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 小程序端四个端口的替身。
 *
 * <p>要点：{@code (appid, openid)} 才是唯一锚点（企划书 10.2），
 * 所以 {@code upsert} 必须真的按这个联合键做"存在则复用主键"，
 * 否则"同 code 重复登录不产生新用户"的断言会假绿。</p>
 */
public final class MiniProgramFakes {

    private MiniProgramFakes() {
    }

    /** code → openid/unionid 交换，可注入"code 已失效"。 */
    public static final class Session implements MiniProgramSessionPort {

        public SessionResult next = new SessionResult("wxapp-1", "o-openid-1", "union-1", "sk-1");
        public RuntimeException error;

        @Override
        public SessionResult exchange(String appId, String code) {
            if (error != null) {
                throw error;
            }
            return new SessionResult(appId, next.openid(), next.unionid(), next.sessionKey());
        }

        /** 便捷构造：模拟 code 已被使用（微信侧的行为是返回错误而不是新的 openid）。 */
        public RuntimeException invalidCode() {
            return new DomainException(ErrorCodes.PARAM_INVALID, "code 已失效");
        }
    }

    /** 小程序令牌签发与解析。 */
    public static final class Token implements MpSessionTokenPort {

        private final MutableClock clock;
        private final Map<String, MpClaims> issued = new LinkedHashMap<>();

        public Token(MutableClock clock) {
            this.clock = clock;
        }

        @Override
        public IssuedMpToken issue(long mpUserId, String appId, String openid) {
            String token = "mp-token-" + mpUserId + "-" + (issued.size() + 1);
            Instant expiresAt = clock.instant().plusSeconds(7200);
            issued.put(token, new MpClaims(mpUserId, appId, openid, expiresAt));
            return new IssuedMpToken(token, expiresAt);
        }

        @Override
        public Optional<MpClaims> parse(String token) {
            return Optional.ofNullable(issued.get(token));
        }
    }

    /** mp_user 仓储：(appid, openid) 联合唯一，upsert 幂等。 */
    public static final class MpUsers implements MpUserRepository {

        private final Map<String, Long> idByCompositeKey = new LinkedHashMap<>();
        private final Map<Long, MpUser> byId = new LinkedHashMap<>();
        private long sequence;
        public int insertCount;
        public int updateCount;

        @Override
        public Optional<MpUser> findByAppIdAndOpenId(String appId, String openid) {
            Long id = idByCompositeKey.get(appId + "|" + openid);
            return id == null ? Optional.empty() : findById(id);
        }

        @Override
        public Optional<MpUser> findById(long id) {
            return Optional.ofNullable(byId.get(id));
        }

        @Override
        public long upsert(MpUser user) {
            Long existingId = idByCompositeKey.get(user.appId() + "|" + user.openid());
            long id;
            if (existingId == null) {
                id = user.id() != 0 ? user.id() : ++sequence;
                insertCount++;
            } else {
                id = existingId;
                updateCount++;
            }
            sequence = Math.max(sequence, id);
            byId.put(id, new MpUser(id, user.tenantId(), user.appId(), user.openid(), user.unionid(),
                user.businessId(), user.merchantId(), user.storeId(), user.createdAt(), user.updatedAt()));
            idByCompositeKey.put(user.appId() + "|" + user.openid(), id);
            return id;
        }

        public int size() {
            return byId.size();
        }
    }

    /** 回调地址提供：由服务端决定，绝不接受前端传入（企划书 11.6 A10）。 */
    public static final class NotifyUrl implements NotifyUrlProvider {

        public int calls;
        public String lastMerchant = "";

        @Override
        public String forMerchant(long merchantId) {
            calls++;
            lastMerchant = "https://pay.example.com/api/v1/notify/wechat/" + merchantId;
            return lastMerchant;
        }
    }

    /** paySign 参数生成：返回可断言的固定结构。 */
    public static final class PayParams implements JsapiPayParamsPort {

        public int calls;
        public String lastPrepayId;

        @Override
        public Map<String, String> buildPayParams(long merchantId, String appId, String prepayId) {
            calls++;
            lastPrepayId = prepayId;
            Map<String, String> params = new LinkedHashMap<>();
            params.put("appId", appId);
            params.put("timeStamp", "1796000000");
            params.put("nonceStr", "nonce-fixed");
            params.put("package", "prepay_id=" + prepayId);
            params.put("signType", "RSA");
            params.put("paySign", "signed-by-merchant-key");
            return params;
        }
    }
}
