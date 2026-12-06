package io.github.wxmc.adapter.wechat.cert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.wechat.support.FakeCertificateSource;
import io.github.wxmc.adapter.wechat.support.MutableClock;
import io.github.wxmc.adapter.wechat.support.TestCertificates;
import io.github.wxmc.adapter.wechat.support.WechatTestFixtures;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 平台证书缓存/轮换测试。
 *
 * <p>覆盖的是企划书 11.3 里最容易被忽略的风险：<b>证书轮换当天全站验签失败</b>。
 * 因此重点断言：新旧并存、未命中强制刷新一次、失败后节流、过期证书被剔除、告警钩子被调用。</p>
 */
class PlatformCertManagerTest {

    private static final long MERCHANT_ID = WechatTestFixtures.MERCHANT_ID;
    private static final TestCertificates OLD_CERT = TestCertificates.generate("WXMC-PLATFORM-OLD", 30);
    private static final TestCertificates NEW_CERT = TestCertificates.generate("WXMC-PLATFORM-NEW", 365);

    private final MutableClock clock = MutableClock.at("2026-12-06T00:00:00Z");

    @Test
    @DisplayName("按序列号命中缓存，新旧证书并存")
    void caches_certificates_by_serial() {
        FakeCertificateSource source = new FakeCertificateSource(List.of(
            WechatTestFixtures.platformCertificate(OLD_CERT),
            WechatTestFixtures.platformCertificate(NEW_CERT)));
        PlatformCertManager manager = WechatTestFixtures.certManager(source, clock);

        X509Certificate oldCert = manager.requireCertificate(MERCHANT_ID, OLD_CERT.serialNo());
        X509Certificate newCert = manager.requireCertificate(MERCHANT_ID, NEW_CERT.serialNo());

        assertThat(oldCert).isEqualTo(OLD_CERT.certificate());
        assertThat(newCert).isEqualTo(NEW_CERT.certificate());
        assertThat(source.fetchCount()).as("两张证书共用一次拉取").isEqualTo(1);
        assertThat(manager.cachedCertificates(MERCHANT_ID)).hasSize(2);
    }

    @Test
    @DisplayName("序列号大小写不敏感（微信下发大写，证书序列号可能小写）")
    void serial_matching_is_case_insensitive() {
        FakeCertificateSource source = new FakeCertificateSource(
            List.of(WechatTestFixtures.platformCertificate(OLD_CERT)));
        PlatformCertManager manager = WechatTestFixtures.certManager(source, clock);

        assertThat(manager.requireCertificate(MERCHANT_ID, OLD_CERT.serialNo().toLowerCase(java.util.Locale.ROOT)))
            .isEqualTo(OLD_CERT.certificate());
    }

    @Test
    @DisplayName("未命中 Wechatpay-Serial 时强制刷新一次再验（证书刚轮换的场景）")
    void unknown_serial_triggers_one_forced_refresh() {
        List<PlatformCertificate> current = new ArrayList<>(List.of(
            WechatTestFixtures.platformCertificate(OLD_CERT)));
        FakeCertificateSource source = new FakeCertificateSource(() -> current);
        PlatformCertManager manager = WechatTestFixtures.certManager(source, clock);
        manager.requireCertificate(MERCHANT_ID, OLD_CERT.serialNo());
        assertThat(source.fetchCount()).isEqualTo(1);

        // 微信侧刚轮换出新证书，而每日定时刷新还没跑：第一次未命中必须触发一次刷新。
        current.add(WechatTestFixtures.platformCertificate(NEW_CERT));

        assertThat(manager.requireCertificate(MERCHANT_ID, NEW_CERT.serialNo()))
            .isEqualTo(NEW_CERT.certificate());
        assertThat(source.fetchCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("刷新后仍无该序列号：抛类型化异常，并在节流窗口内不再刷新（防打爆微信接口）")
    void unknown_serial_is_throttled_after_miss() {
        FakeCertificateSource source = new FakeCertificateSource(
            List.of(WechatTestFixtures.platformCertificate(OLD_CERT)));
        PlatformCertManager manager = WechatTestFixtures.certManager(source, clock);

        assertThatThrownBy(() -> manager.requireCertificate(MERCHANT_ID, "DEADBEEF"))
            .isInstanceOf(PlatformCertificateException.class)
            .satisfies(ex -> assertThat(((PlatformCertificateException) ex).reason())
                .isEqualTo(PlatformCertificateException.Reason.NOT_FOUND));
        int fetchesAfterFirstMiss = source.fetchCount();

        assertThatThrownBy(() -> manager.requireCertificate(MERCHANT_ID, "CAFEBABE"))
            .isInstanceOf(PlatformCertificateException.class);
        assertThat(source.fetchCount())
            .as("节流窗口内的伪造序列号不应再触发拉取")
            .isEqualTo(fetchesAfterFirstMiss);

        clock.advance(Duration.ofSeconds(31));
        assertThatThrownBy(() -> manager.requireCertificate(MERCHANT_ID, "CAFEBABE"))
            .isInstanceOf(PlatformCertificateException.class);
        assertThat(source.fetchCount()).isEqualTo(fetchesAfterFirstMiss + 1);
    }

    @Test
    @DisplayName("并发未命中只真正拉取一次")
    void concurrent_misses_fetch_once() throws Exception {
        FakeCertificateSource source = new FakeCertificateSource(
            List.of(WechatTestFixtures.platformCertificate(OLD_CERT)));
        PlatformCertManager manager = WechatTestFixtures.certManager(source, clock);
        int threads = 20;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger failures = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int index = 0; index < threads; index++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        if (manager.requireCertificate(MERCHANT_ID, OLD_CERT.serialNo()) == null) {
                            failures.incrementAndGet();
                        }
                    } catch (RuntimeException | InterruptedException ex) {
                        failures.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failures.get()).isZero();
        assertThat(source.fetchCount()).as("同一个商户的并发未命中只应拉取一次").isEqualTo(1);
    }

    @Test
    @DisplayName("旧证书仍有效时保留（新旧并存），过期后从缓存剔除")
    void expired_certificates_are_pruned() {
        FakeCertificateSource source = new FakeCertificateSource(
            List.of(WechatTestFixtures.platformCertificate(OLD_CERT)));
        PlatformCertManager manager = WechatTestFixtures.certManager(source, clock);
        manager.refresh(MERCHANT_ID);

        // 让旧证书过期，再刷新出一张新证书：旧的不应再被返回。
        clock.advance(Duration.ofDays(31));
        source.update(List.of(WechatTestFixtures.platformCertificate(NEW_CERT)));
        manager.refresh(MERCHANT_ID);

        assertThat(manager.cachedCertificates(MERCHANT_ID)).hasSize(1);
        assertThatThrownBy(() -> manager.requireCertificate(MERCHANT_ID, OLD_CERT.serialNo()))
            .isInstanceOf(PlatformCertificateException.class);
    }

    @Test
    @DisplayName("证书临近到期时回调告警钩子")
    void expiring_certificate_notifies_listener() {
        TestCertificates expiring = TestCertificates.generate("WXMC-EXPIRING", 3);
        FakeCertificateSource source = new FakeCertificateSource(
            List.of(WechatTestFixtures.platformCertificate(expiring)));
        List<String> alerts = new ArrayList<>();
        PlatformCertManager manager = new PlatformCertManager(source, clock, Duration.ofSeconds(30),
            Duration.ofDays(7), new PlatformCertExpiryListener() {
                @Override
                public void onExpiringSoon(long merchantId, PlatformCertificate certificate, Duration remaining) {
                    alerts.add("soon:" + certificate.serialNo());
                }

                @Override
                public void onExpired(long merchantId, PlatformCertificate certificate) {
                    alerts.add("expired:" + certificate.serialNo());
                }

                @Override
                public void onRefreshFailed(long merchantId, RuntimeException cause) {
                    alerts.add("failed");
                }
            });

        manager.refresh(MERCHANT_ID);

        assertThat(alerts).containsExactly("soon:" + expiring.serialNo());
    }

    @Test
    @DisplayName("刷新失败：保留旧缓存可用，并回调失败钩子")
    void refresh_failure_keeps_previous_certificates() {
        FakeCertificateSource source = new FakeCertificateSource(
            List.of(WechatTestFixtures.platformCertificate(OLD_CERT)));
        List<String> alerts = new ArrayList<>();
        PlatformCertManager manager = new PlatformCertManager(source, clock, Duration.ofSeconds(30),
            Duration.ofDays(7), new PlatformCertExpiryListener() {
                @Override
                public void onExpiringSoon(long merchantId, PlatformCertificate certificate, Duration remaining) {
                    // 本用例不关心
                }

                @Override
                public void onExpired(long merchantId, PlatformCertificate certificate) {
                    // 本用例不关心
                }

                @Override
                public void onRefreshFailed(long merchantId, RuntimeException cause) {
                    alerts.add("failed");
                }
            });
        manager.refresh(MERCHANT_ID);

        source.failWith(new PlatformCertificateException(
            PlatformCertificateException.Reason.FETCH_FAILED, "模拟网络失败", true));
        assertThatThrownBy(() -> manager.refresh(MERCHANT_ID)).isInstanceOf(PlatformCertificateException.class);

        assertThat(alerts).containsExactly("failed");
        assertThat(manager.requireCertificate(MERCHANT_ID, OLD_CERT.serialNo()))
            .as("一次刷新失败不能丢掉手上可用的证书")
            .isEqualTo(OLD_CERT.certificate());
    }

    @Test
    @DisplayName("全量刷新报告失败商户，不影响其它商户")
    void refresh_all_reports_failures() {
        FakeCertificateSource source = new FakeCertificateSource(
            List.of(WechatTestFixtures.platformCertificate(OLD_CERT)));
        PlatformCertManager manager = WechatTestFixtures.certManager(source, clock);
        manager.refresh(MERCHANT_ID);
        manager.refresh(99L);
        source.failWith(new PlatformCertificateException(
            PlatformCertificateException.Reason.FETCH_FAILED, "模拟失败", true));

        PlatformCertManager.RefreshReport report = manager.refreshAll();

        assertThat(report.total()).isEqualTo(2);
        assertThat(report.failed()).isEqualTo(2);
        assertThat(report.allSucceeded()).isFalse();
    }

    @Test
    @DisplayName("缺少序列号直接拒绝（不允许空序列号也能验签）")
    void blank_serial_is_rejected() {
        FakeCertificateSource source = new FakeCertificateSource(
            List.of(WechatTestFixtures.platformCertificate(OLD_CERT)));
        PlatformCertManager manager = WechatTestFixtures.certManager(source, clock);

        assertThatThrownBy(() -> manager.requireCertificate(MERCHANT_ID, " "))
            .isInstanceOf(PlatformCertificateException.class);
        assertThat(source.fetchCount()).isZero();
    }
}
