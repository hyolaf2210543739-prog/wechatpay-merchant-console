package io.github.wxmc.adapter.wechat;

import io.github.wxmc.adapter.wechat.cert.PlatformCertManager;
import io.github.wxmc.adapter.wechat.channel.WechatPayChannel;
import io.github.wxmc.adapter.wechat.credential.MerchantCredentialProvider;
import io.github.wxmc.adapter.wechat.credential.WechatMerchantCredential;
import io.github.wxmc.adapter.wechat.http.WechatHttpClient;
import io.github.wxmc.application.port.ChannelRegistry;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.PayChannel;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 微信渠道注册表：按商户装配并缓存 {@link PayChannel}（{@code ChannelRegistry} 的微信侧实现）。
 *
 * <p><b>为什么按商户缓存而不是每次新建</b>：构造一个渠道要解析私钥 PEM、
 * 建立 {@code WechatApiCaller}、{@code WechatNotifyVerifier}，这些都涉及密码学运算；
 * 每笔支付做一次会显著抬高 P99（企划书 12.1）。缓存 TTL 默认 10 分钟，
 * 证书/密钥轮换后最多 10 分钟生效，且新证书通常提前 24h 就并存，够用。</p>
 *
 * <p><b>失败失效重取</b>：</p>
 * <ul>
 *   <li>凭据加载失败（证书没配、KEK 解不开）直接向上抛 {@link ChannelException}，
 *       不缓存失败结果，下一次请求会重新尝试；</li>
 *   <li>渠道运行中遇到 401/403 鉴权失败，会通过回调把该商户的凭据与渠道缓存一起清掉
 *       （见 {@code WechatPayChannel} 的 {@code credentialInvalidator}），
 *       实现"商户轮换证书后自愈"，不必重启进程；</li>
 *   <li>手工轮换/停用商户时调 {@link #invalidate(long)}。</li>
 * </ul>
 *
 * <p>{@code resolve} 的 {@code appId}/{@code subAppId} 参数不参与缓存键：
 * 一次调用用哪个 appid 是<b>每次请求</b>的上下文（{@code ChannelContext}），
 * 而私钥/APIv3 密钥是<b>商户</b>维度的。把 appid 放进缓存键会导致同一商户
 * 因为 appid 组合不同而重复解析私钥。</p>
 */
public final class WechatChannelRegistry implements ChannelRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(WechatChannelRegistry.class);

    private final MerchantCredentialProvider credentialProvider;
    private final WechatHttpClient httpClient;
    private final PlatformCertManager certManager;
    private final WechatPaySettings settings;
    private final Clock clock;
    private final Duration channelCacheTtl;
    private final ConcurrentHashMap<Long, CachedChannel> channels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ReentrantLock> locks = new ConcurrentHashMap<>();

    public WechatChannelRegistry(MerchantCredentialProvider credentialProvider, WechatHttpClient httpClient,
                                 PlatformCertManager certManager, WechatPaySettings settings, Clock clock) {
        this.credentialProvider = Objects.requireNonNull(credentialProvider, "credentialProvider");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.certManager = Objects.requireNonNull(certManager, "certManager");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.channelCacheTtl = settings.channelCacheTtl();
    }

    @Override
    public PayChannel resolve(ChannelType channel, long merchantId, String appId, String subAppId) {
        if (channel != ChannelType.WECHAT_PAY) {
            // 目前只有微信一个渠道；P2 接支付宝时由另一个 registry 组合（企划书 16.2）。
            throw new ChannelException("不支持的支付渠道: " + channel, "UNSUPPORTED_CHANNEL", false);
        }
        if (merchantId <= 0) {
            throw new ChannelException("merchantId 不合法: " + merchantId, "PARAM_ERROR", false);
        }
        Instant now = clock.instant();
        CachedChannel cached = channels.get(merchantId);
        if (cached != null && cached.usable(now)) {
            return cached.channel();
        }
        ReentrantLock lock = locks.computeIfAbsent(merchantId, id -> new ReentrantLock());
        lock.lock();
        try {
            Instant lockNow = clock.instant();
            CachedChannel rechecked = channels.get(merchantId);
            if (rechecked != null && rechecked.usable(lockNow)) {
                return rechecked.channel();
            }
            WechatPayChannel built = build(merchantId);
            channels.put(merchantId, new CachedChannel(built, lockNow.plus(channelCacheTtl)));
            return built;
        } catch (RuntimeException ex) {
            // 失败不缓存：证书问题的修复动作通常在几秒内完成（导入新证书），
            // 缓存失败结果会让修复之后还要等 TTL 才恢复。
            channels.remove(merchantId);
            throw ex;
        } finally {
            lock.unlock();
        }
    }

    private WechatPayChannel build(long merchantId) {
        WechatMerchantCredential credential = credentialProvider.load(merchantId);
        LOG.info("装配微信渠道客户端 merchantId={} mchid={} serial={}", merchantId, credential.merchantNo(),
            credential.serialNo());
        return new WechatPayChannel(credential, httpClient, certManager, settings, clock, () -> invalidate(merchantId));
    }

    /** 失效某商户的渠道客户端与凭据缓存（证书轮换、密钥重置、鉴权失败后调用）。 */
    public void invalidate(long merchantId) {
        boolean removedChannel = channels.remove(merchantId) != null;
        if (credentialProvider instanceof io.github.wxmc.adapter.wechat.credential.WechatCredentialCache cache) {
            cache.invalidate(merchantId);
        }
        certManager.clear(merchantId);
        if (removedChannel) {
            LOG.info("微信渠道客户端缓存已失效 merchantId={}", merchantId);
        }
    }

    public void invalidateAll() {
        channels.clear();
        locks.clear();
        if (credentialProvider instanceof io.github.wxmc.adapter.wechat.credential.WechatCredentialCache cache) {
            cache.invalidateAll();
        }
        certManager.clearAll();
    }

    /**
     * 刷新所有已缓存商户的平台证书。
     *
     * <p>给 bootstrap 的每日定时任务（例如 02:00 对账前）调用；本模块不自己起线程，
     * 因为"什么时候跑定时任务"属于部署编排，不该藏在适配层里。</p>
     */
    public PlatformCertManager.RefreshReport refreshPlatformCertificates() {
        return certManager.refreshAll();
    }

    /** 当前已缓存渠道数量（诊断/指标用）。 */
    public int cachedChannelCount() {
        return channels.size();
    }

    private record CachedChannel(PayChannel channel, Instant expiresAt) {

        boolean usable(Instant now) {
            return now.isBefore(expiresAt);
        }
    }
}
