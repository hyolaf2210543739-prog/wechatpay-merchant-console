package io.github.wxmc.adapter.wechat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.wechat.cert.PlatformCertManager;
import io.github.wxmc.adapter.wechat.channel.WechatPayChannel;
import io.github.wxmc.adapter.wechat.credential.MerchantCredentialProvider;
import io.github.wxmc.adapter.wechat.credential.WechatCredentialCache;
import io.github.wxmc.adapter.wechat.credential.WechatMerchantCredential;
import io.github.wxmc.adapter.wechat.support.FakeCertificateSource;
import io.github.wxmc.adapter.wechat.support.MockWechatHttpClient;
import io.github.wxmc.adapter.wechat.support.MutableClock;
import io.github.wxmc.adapter.wechat.support.TestCertificates;
import io.github.wxmc.adapter.wechat.support.WechatTestFixtures;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.PayChannel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 渠道注册表测试：按商户装配、缓存、失效重取。
 *
 * <p>要防的事故是"证书轮换后进程还在用旧私钥"——所以这里既测正常缓存命中，
 * 也测"鉴权失败后自动失效、下次重取凭据"这条自愈路径。</p>
 */
class WechatChannelRegistryTest {

    private static final TestCertificates MERCHANT = TestCertificates.generate("WXMC-MERCHANT", 365);
    private static final TestCertificates PLATFORM = TestCertificates.generate("WXMC-PLATFORM", 365);

    private final MockWechatHttpClient http = new MockWechatHttpClient();
    private final MutableClock clock = MutableClock.at("2026-12-06T00:00:00Z");
    private final AtomicInteger credentialLoads = new AtomicInteger();

    @Test
    @DisplayName("同一商户重复 resolve 复用同一实例（避免每笔支付都解析私钥）")
    void resolves_and_caches_channel_per_merchant() {
        WechatChannelRegistry registry = registry(provider());

        PayChannel first = registry.resolve(ChannelType.WECHAT_PAY, WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.APP_ID, null);
        PayChannel second = registry.resolve(ChannelType.WECHAT_PAY, WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.APP_ID, null);

        assertThat(first).isInstanceOf(WechatPayChannel.class).isSameAs(second);
        assertThat(credentialLoads.get()).isEqualTo(1);
        assertThat(registry.cachedChannelCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("缓存 TTL 到期后重新装配（证书轮换最多 TTL 后生效）")
    void rebuilds_after_cache_ttl() {
        WechatChannelRegistry registry = registry(provider());
        PayChannel first = registry.resolve(ChannelType.WECHAT_PAY, WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.APP_ID, null);

        clock.advance(Duration.ofMinutes(11));
        PayChannel second = registry.resolve(ChannelType.WECHAT_PAY, WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.APP_ID, null);

        assertThat(second).isNotSameAs(first);
        assertThat(credentialLoads.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("手工失效后立即重取凭据（商户轮换证书的运维动作）")
    void invalidate_forces_reload() {
        WechatChannelRegistry registry = registry(provider());
        PayChannel first = registry.resolve(ChannelType.WECHAT_PAY, WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.APP_ID, null);

        registry.invalidate(WechatTestFixtures.MERCHANT_ID);
        PayChannel second = registry.resolve(ChannelType.WECHAT_PAY, WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.APP_ID, null);

        assertThat(second).isNotSameAs(first);
        assertThat(credentialLoads.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("运行中 401：渠道回调让注册表失效，下次 resolve 重新解密凭据（自愈）")
    void unauthorized_response_self_heals_credential_cache() {
        WechatChannelRegistry registry = registry(provider());
        PayChannel channel = registry.resolve(ChannelType.WECHAT_PAY, WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.APP_ID, null);
        http.enqueueStatus(401, "{\"code\":\"SIGN_ERROR\",\"message\":\"签名错误\"}");

        assertThatThrownBy(() -> channel.query("T001", new io.github.wxmc.domain.channel.ChannelContext(
            WechatTestFixtures.MERCHANT_ID, WechatTestFixtures.MERCHANT_NO,
            io.github.wxmc.domain.merchant.MerchantType.NORMAL, null, WechatTestFixtures.APP_ID, null)))
            .isInstanceOf(ChannelException.class);
        assertThat(registry.cachedChannelCount()).isZero();

        registry.resolve(ChannelType.WECHAT_PAY, WechatTestFixtures.MERCHANT_ID, WechatTestFixtures.APP_ID, null);
        assertThat(credentialLoads.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("凭据加载失败不缓存失败结果（修好证书后立刻可用）")
    void credential_failure_is_not_cached() {
        MerchantCredentialProvider failing = merchantId -> {
            credentialLoads.incrementAndGet();
            throw new ChannelException("商户未导入证书", "CREDENTIAL_MISSING", false);
        };
        WechatChannelRegistry registry = registry(failing);

        assertThatThrownBy(() -> registry.resolve(ChannelType.WECHAT_PAY, WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.APP_ID, null)).isInstanceOf(ChannelException.class);
        assertThatThrownBy(() -> registry.resolve(ChannelType.WECHAT_PAY, WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.APP_ID, null)).isInstanceOf(ChannelException.class);

        assertThat(credentialLoads.get()).isEqualTo(2);
        assertThat(registry.cachedChannelCount()).isZero();
    }

    @Test
    @DisplayName("非微信渠道与非法商户号：明确拒绝")
    void rejects_unsupported_requests() {
        WechatChannelRegistry registry = registry(provider());

        assertThatThrownBy(() -> registry.resolve(null, WechatTestFixtures.MERCHANT_ID, "app", null))
            .isInstanceOf(ChannelException.class);
        assertThatThrownBy(() -> registry.resolve(ChannelType.WECHAT_PAY, 0L, "app", null))
            .isInstanceOfSatisfying(ChannelException.class,
                ex -> assertThat(ex.channelCode()).isEqualTo("PARAM_ERROR"));
    }

    @Test
    @DisplayName("凭据缓存：TTL 内复用、失效后重取、失败不缓存")
    void credential_cache_behaviour() {
        AtomicInteger loads = new AtomicInteger();
        WechatMerchantCredential credential = WechatTestFixtures.credential(MERCHANT);
        WechatCredentialCache cache = new WechatCredentialCache(merchantId -> {
            loads.incrementAndGet();
            return credential;
        }, Duration.ofMinutes(10), clock);

        assertThat(cache.load(1L)).isSameAs(credential);
        assertThat(cache.load(1L)).isSameAs(credential);
        assertThat(loads.get()).isEqualTo(1);

        cache.invalidate(1L);
        cache.load(1L);
        assertThat(loads.get()).isEqualTo(2);

        clock.advance(Duration.ofMinutes(11));
        cache.load(1L);
        assertThat(loads.get()).isEqualTo(3);

        WechatCredentialCache failing = new WechatCredentialCache(merchantId -> {
            throw new ChannelException("解密失败", "SECRET_DECRYPT_FAILED", false);
        }, Duration.ofMinutes(10), clock);
        assertThatThrownBy(() -> failing.load(2L)).isInstanceOf(ChannelException.class);
        assertThatThrownBy(() -> failing.load(2L)).isInstanceOf(ChannelException.class);
    }

    @Test
    @DisplayName("平台证书每日刷新委托给 PlatformCertManager（定时任务从这里触发）")
    void refreshes_platform_certificates() {
        FakeCertificateSource source = new FakeCertificateSource(
            List.of(WechatTestFixtures.platformCertificate(PLATFORM)));
        PlatformCertManager certManager = WechatTestFixtures.certManager(source, clock);
        certManager.refresh(WechatTestFixtures.MERCHANT_ID);
        assertThat(source.fetchCount()).isEqualTo(1);
        WechatChannelRegistry registry = new WechatChannelRegistry(provider(), http, certManager,
            WechatPaySettings.defaults(), clock);

        PlatformCertManager.RefreshReport report = registry.refreshPlatformCertificates();

        assertThat(report.total()).isEqualTo(1);
        assertThat(report.failed()).isZero();
        assertThat(source.fetchCount()).isEqualTo(2);
    }

    private MerchantCredentialProvider provider() {
        return merchantId -> {
            credentialLoads.incrementAndGet();
            return WechatTestFixtures.credential(MERCHANT);
        };
    }

    private WechatChannelRegistry registry(MerchantCredentialProvider provider) {
        return registry(provider, new FakeCertificateSource(
            List.of(WechatTestFixtures.platformCertificate(PLATFORM))));
    }

    private WechatChannelRegistry registry(MerchantCredentialProvider provider, FakeCertificateSource source) {
        PlatformCertManager certManager = WechatTestFixtures.certManager(source, clock);
        return new WechatChannelRegistry(provider, http, certManager, WechatPaySettings.defaults(), clock);
    }
}
