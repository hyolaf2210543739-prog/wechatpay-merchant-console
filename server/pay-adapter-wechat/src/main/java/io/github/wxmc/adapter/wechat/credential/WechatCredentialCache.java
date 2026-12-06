package io.github.wxmc.adapter.wechat.credential;

import io.github.wxmc.domain.channel.ChannelException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 凭据的本地短 TTL 缓存（装饰在 bootstrap 提供的 {@link MerchantCredentialProvider} 之上）。
 *
 * <p><b>为什么还需要一层缓存</b>：一次支付链路里会用到凭据好几次（签名、拉平台证书、
 * 解密回调），而底层每次 load 都可能触发一次 KEK 解密与审计写入。缓存把"每笔请求一次解密"
 * 降为"每个 TTL 一次"，同时保证证书轮换后最多 {@code ttl} 内生效。</p>
 *
 * <p><b>失败不缓存</b>：load 抛异常时条目直接不落缓存，下一次请求会重试解密，
 * 避免"偶发一次解封失败被缓存成 10 分钟的持续故障"。</p>
 */
public final class WechatCredentialCache implements MerchantCredentialProvider {

    private static final Logger LOG = LoggerFactory.getLogger(WechatCredentialCache.class);

    private final MerchantCredentialProvider delegate;
    private final Duration ttl;
    private final Clock clock;
    private final ConcurrentHashMap<Long, Entry> cache = new ConcurrentHashMap<>();

    public WechatCredentialCache(MerchantCredentialProvider delegate, Duration ttl, Clock clock) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("ttl 必须为正");
        }
    }

    @Override
    public WechatMerchantCredential load(long merchantId) {
        Instant now = clock.instant();
        Entry cached = cache.get(merchantId);
        if (cached != null && cached.usable(now)) {
            return cached.credential();
        }
        WechatMerchantCredential credential = delegate.load(merchantId);
        if (credential == null) {
            throw new ChannelException("商户凭据缺失 merchantId=" + merchantId, "CREDENTIAL_MISSING", false);
        }
        cache.put(merchantId, new Entry(credential, now.plus(ttl)));
        return credential;
    }

    /** 失效单个商户（证书轮换、密钥重置、鉴权类错误之后调用）。 */
    public void invalidate(long merchantId) {
        boolean removed = cache.remove(merchantId) != null;
        if (removed) {
            LOG.info("凭据缓存已失效 merchantId={}", merchantId);
        }
    }

    public void invalidateAll() {
        cache.clear();
    }

    private record Entry(WechatMerchantCredential credential, Instant expiresAt) {

        boolean usable(Instant now) {
            return now.isBefore(expiresAt);
        }
    }
}
