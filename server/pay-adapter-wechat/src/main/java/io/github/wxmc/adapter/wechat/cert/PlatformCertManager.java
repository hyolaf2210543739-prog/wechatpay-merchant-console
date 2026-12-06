package io.github.wxmc.adapter.wechat.cert;

import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 平台证书缓存与轮换（企划书 11.3「平台证书轮换（必做）」）。
 *
 * <p><b>不这么做的后果</b>：微信平台证书会滚动更新。如果只缓存"当前那一张"，
 * 某个凌晨换证之后，全站回调会突然全部验签失败——而且从业务日志上只能看到"验签失败"，
 * 极难判断是"有人在伪造"还是"我们的证书旧了"。</p>
 *
 * <p><b>本类的四条规则</b>：</p>
 * <ol>
 *   <li>按商户维度缓存 {@code serial_no → 证书} 的不可变快照，新旧证书<b>并存</b>，
 *       只按请求头 {@code Wechatpay-Serial} 精确命中；</li>
 *   <li>未命中时<b>强制刷新一次</b>再验签（应对"微信刚换证、每日定时刷新还没到"的窗口）；</li>
 *   <li>强制刷新有最小间隔节流（默认 30s）：否则伪造一个随机序列号的回调就能把
 *       微信证书接口和我们的线程池一起打爆——这是一个真实的放大攻击面；</li>
 *   <li>只保留未过期的旧证书，并在证书临近/已经过期时回调告警钩子。</li>
 * </ol>
 *
 * <p><b>线程安全</b>：每商户一把 {@link ReentrantLock}，快照 {@code volatile} 整体替换
 * （读无锁、写互斥），因此并发验签不会互相阻塞，也不会读到"半个证书表"。
 * 同一商户并发未命中时只会真正拉取一次。</p>
 */
public final class PlatformCertManager {

    private static final Logger LOG = LoggerFactory.getLogger(PlatformCertManager.class);

    private final PlatformCertificateSource source;
    private final Clock clock;
    private final Duration minRefreshInterval;
    private final Duration expiryWarningWindow;
    private final PlatformCertExpiryListener listener;
    private final ConcurrentHashMap<Long, MerchantCertCache> caches = new ConcurrentHashMap<>();

    public PlatformCertManager(PlatformCertificateSource source, Clock clock, Duration minRefreshInterval,
                               Duration expiryWarningWindow, PlatformCertExpiryListener listener) {
        this.source = Objects.requireNonNull(source, "source");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.minRefreshInterval = Objects.requireNonNull(minRefreshInterval, "minRefreshInterval");
        this.expiryWarningWindow = Objects.requireNonNull(expiryWarningWindow, "expiryWarningWindow");
        this.listener = listener == null ? PlatformCertExpiryListener.noop() : listener;
    }

    /**
     * 只为验签准备：命中缓存就返回证书，未命中则强制刷新一次再查，仍失败抛类型化异常。
     *
     * @throws PlatformCertificateException 序列号不在缓存、且刷新后仍不存在（或刷新失败）
     */
    public X509Certificate requireCertificate(long merchantId, String serialNo) {
        if (serialNo == null || serialNo.isBlank()) {
            throw new PlatformCertificateException(PlatformCertificateException.Reason.NOT_FOUND,
                "回调缺少 Wechatpay-Serial 头", false);
        }
        MerchantCertCache cache = cacheOf(merchantId);
        Instant now = clock.instant();
        PlatformCertificate cached = usable(cache.find(serialNo), now);
        if (cached != null) {
            return cached.certificate();
        }
        cache.lock.lock();
        try {
            Instant lockNow = clock.instant();
            cached = usable(cache.find(serialNo), lockNow);
            if (cached != null) {
                return cached.certificate();
            }
            if (cache.isThrottled(lockNow, minRefreshInterval)) {
                // 节流命中：不刷新，直接报未命中，让上层回 401 并留痕（微信会重试）。
                throw new PlatformCertificateException(PlatformCertificateException.Reason.NOT_FOUND,
                    "平台证书未命中且处于刷新节流窗口 merchantId=" + merchantId + " serial=" + serialNo, false);
            }
            fetchIntoCache(merchantId, cache);
            cached = usable(cache.find(serialNo), clock.instant());
            if (cached == null) {
                // 刷新成功但目标序列号不存在：记一次"未命中"，让后续伪造序列号的回调走退避，
                // 否则攻击者可以用随机序列号把微信证书接口变成放大器。
                cache.markMiss(clock.instant());
                throw new PlatformCertificateException(PlatformCertificateException.Reason.NOT_FOUND,
                    "刷新后仍找不到平台证书 merchantId=" + merchantId + " serial=" + serialNo, false);
            }
            return cached.certificate();
        } finally {
            cache.lock.unlock();
        }
    }

    /** 只查缓存（不发网络请求），用于诊断与"先看有没有再说"。 */
    public Optional<PlatformCertificate> find(long merchantId, String serialNo) {
        MerchantCertCache cache = caches.get(merchantId);
        if (cache == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(usable(cache.find(serialNo), clock.instant()));
    }

    /**
     * 强制刷新单个商户（每日定时任务、证书轮换后手工触发）。
     *
     * @throws PlatformCertificateException 拉取失败（此时旧缓存保留，不会因为一次失败丢掉可用的验签能力）
     */
    public void refresh(long merchantId) {
        MerchantCertCache cache = cacheOf(merchantId);
        cache.lock.lock();
        try {
            fetchIntoCache(merchantId, cache);
        } finally {
            cache.lock.unlock();
        }
    }

    /**
     * 刷新所有已建立缓存的商户（供 bootstrap 的每日定时任务调用，例如 02:00 对账前后）。
     *
     * <p>单商户失败不影响其它商户：告警要一条条发，但不能因为一家商户证书接口抽风就整批不刷新。</p>
     */
    public RefreshReport refreshAll() {
        List<Long> failed = new ArrayList<>();
        int total = 0;
        for (Long merchantId : new ArrayList<>(caches.keySet())) {
            total++;
            try {
                refresh(merchantId);
            } catch (RuntimeException ex) {
                failed.add(merchantId);
                LOG.error("平台证书刷新失败 merchantId={} cause={}", merchantId, ex.toString());
            }
        }
        LOG.info("平台证书全量刷新完成 total={} failed={}", total, failed.size());
        return new RefreshReport(total, failed);
    }

    /** 当前缓存的证书（诊断用：运维要能一眼看到"我们手上到底有哪几张证书、什么时候过期"）。 */
    public List<PlatformCertificate> cachedCertificates(long merchantId) {
        MerchantCertCache cache = caches.get(merchantId);
        return cache == null ? List.of() : List.copyOf(cache.snapshot().values());
    }

    /** 丢弃某商户缓存（商户重新接入、证书作废时调用）。 */
    public void clear(long merchantId) {
        if (caches.remove(merchantId) != null) {
            LOG.info("平台证书缓存已清除 merchantId={}", merchantId);
        }
    }

    public void clearAll() {
        caches.clear();
    }

    private MerchantCertCache cacheOf(long merchantId) {
        return caches.computeIfAbsent(merchantId, id -> new MerchantCertCache());
    }

    private void fetchIntoCache(long merchantId, MerchantCertCache cache) {
        Instant attemptAt = clock.instant();
        cache.markAttempt(attemptAt);
        List<PlatformCertificate> fetched;
        try {
            fetched = source.fetchCertificates(merchantId);
        } catch (RuntimeException ex) {
            cache.markMiss(attemptAt);
            LOG.error("拉取平台证书失败 merchantId={} cause={}", merchantId, ex.toString());
            safeNotify(() -> listener.onRefreshFailed(merchantId, ex));
            throw ex;
        }
        Instant now = clock.instant();
        Map<String, PlatformCertificate> merged = merge(cache.snapshot(), fetched, now);
        cache.replaceSnapshot(merged, now);
        LOG.info("平台证书已更新 merchantId={} count={}", merchantId, merged.size());
        notifyExpiry(merchantId, fetched, now);
    }

    /**
     * 合并新旧证书：新拉到的覆盖同名序列号，旧快照里<b>尚未过期</b>的继续保留。
     *
     * <p>保留旧证书是"新旧并存"的兜底：即便某次接口只返回了新证书，
     * 存量还在重试的旧回调依然验得过，不会因为一次列表不全就丢钱。</p>
     */
    private static Map<String, PlatformCertificate> merge(Map<String, PlatformCertificate> previous,
                                                         List<PlatformCertificate> fetched, Instant now) {
        Map<String, PlatformCertificate> merged = new HashMap<>();
        previous.forEach((serial, cert) -> {
            if (!cert.isExpired(now)) {
                merged.put(serial, cert);
            }
        });
        for (PlatformCertificate cert : fetched) {
            merged.put(PlatformCertificate.normalizeSerial(cert.serialNo()), cert);
        }
        return Collections.unmodifiableMap(merged);
    }

    private void notifyExpiry(long merchantId, List<PlatformCertificate> fetched, Instant now) {
        for (PlatformCertificate cert : fetched) {
            if (cert.isExpired(now)) {
                safeNotify(() -> listener.onExpired(merchantId, cert));
            } else if (cert.isExpiringWithin(now, expiryWarningWindow)) {
                Duration remaining = Duration.between(now, cert.notAfter());
                safeNotify(() -> listener.onExpiringSoon(merchantId, cert, remaining));
            }
        }
    }

    private static PlatformCertificate usable(PlatformCertificate cert, Instant now) {
        return cert != null && !cert.isExpired(now) ? cert : null;
    }

    private static void safeNotify(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            // 告警通道故障不能反过来影响验签主链路。
            LOG.warn("平台证书告警钩子异常: {}", ex.toString());
        }
    }

    private static final class MerchantCertCache {

        private final ReentrantLock lock = new ReentrantLock();
        private volatile Map<String, PlatformCertificate> bySerial = Map.of();
        private volatile Instant lastAttemptAt;
        private volatile Instant lastMissAt;
        private volatile Instant lastSuccessAt;

        PlatformCertificate find(String serialNo) {
            String key = PlatformCertificate.normalizeSerial(serialNo);
            PlatformCertificate direct = bySerial.get(key);
            if (direct != null) {
                return direct;
            }
            for (PlatformCertificate cert : bySerial.values()) {
                if (cert.matchesSerial(serialNo)) {
                    return cert;
                }
            }
            return null;
        }

        Map<String, PlatformCertificate> snapshot() {
            return bySerial;
        }

        void replaceSnapshot(Map<String, PlatformCertificate> snapshot, Instant successAt) {
            this.bySerial = snapshot;
            this.lastSuccessAt = successAt;
        }

        void markAttempt(Instant at) {
            this.lastAttemptAt = at;
        }

        void markMiss(Instant at) {
            this.lastMissAt = at;
        }

        /**
         * 是否处于"刷新退避"窗口。
         *
         * <p>只有<b>失败过</b>才退避：成功刷新后立刻再来一次未知序列号，说明微信真的换了新证书，
         * 这时应当允许再次刷新；而失败后的重试必须节流，否则伪造序列号的回调会变成压垮
         * 微信证书接口的放大器。</p>
         */
        boolean isThrottled(Instant now, Duration minInterval) {
            Instant lastMiss = lastMissAt;
            if (lastMiss == null) {
                return false;
            }
            return now.isBefore(lastMiss.plus(minInterval));
        }

        Instant lastAttemptAt() {
            return lastAttemptAt;
        }

        Instant lastSuccessAt() {
            return lastSuccessAt;
        }
    }

    /** 全量刷新结果（供定时任务打点与告警）。 */
    public record RefreshReport(int total, List<Long> failedMerchantIds) {

        public RefreshReport {
            failedMerchantIds = List.copyOf(failedMerchantIds);
        }

        public int failed() {
            return failedMerchantIds.size();
        }

        public boolean allSucceeded() {
            return failedMerchantIds.isEmpty();
        }
    }
}
