package io.github.wxmc.adapter.wechat.support;

import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.cert.PlatformCertExpiryListener;
import io.github.wxmc.adapter.wechat.cert.PlatformCertManager;
import io.github.wxmc.adapter.wechat.cert.PlatformCertificate;
import io.github.wxmc.adapter.wechat.cert.PlatformCertificateSource;
import io.github.wxmc.adapter.wechat.credential.WechatMerchantCredential;
import io.github.wxmc.domain.merchant.MerchantType;
import java.time.Clock;
import java.time.Duration;

/**
 * 测试夹具：把"造一个可用商户"收敛成一行，避免每个测试重复拼凭据。
 *
 * <p>所有密钥/证书都由 {@link TestCertificates} 在运行时生成，仓库中零密钥文件。</p>
 */
public final class WechatTestFixtures {

    public static final long MERCHANT_ID = 42L;
    public static final String MERCHANT_NO = "1900000109";
    public static final String SERVICE_PROVIDER_NO = "1900000200";
    public static final String APP_ID = "wx8888888888888888";
    public static final String SUB_APP_ID = "wx9999999999999999";
    /** 32 字符的 APIv3 密钥（测试常量，非真实密钥）。 */
    public static final String API_V3_KEY = "01234567890123456789012345678901";

    private WechatTestFixtures() {
    }

    public static WechatMerchantCredential credential(TestCertificates certificates) {
        return new WechatMerchantCredential(MERCHANT_ID, MERCHANT_NO, MerchantType.NORMAL, certificates.serialNo(),
            certificates.privateKeyPem(), API_V3_KEY, APP_ID, "app-secret-not-a-real-one");
    }

    public static WechatMerchantCredential credential(TestCertificates certificates, MerchantType type) {
        return new WechatMerchantCredential(MERCHANT_ID, MERCHANT_NO, type, certificates.serialNo(),
            certificates.privateKeyPem(), API_V3_KEY, APP_ID, "app-secret-not-a-real-one");
    }

    public static PlatformCertificate platformCertificate(TestCertificates certificates) {
        return new PlatformCertificate(certificates.serialNo(), certificates.certificate());
    }

    public static PlatformCertManager certManager(PlatformCertificateSource source, Clock clock) {
        return new PlatformCertManager(source, clock, Duration.ofSeconds(30), Duration.ofDays(7),
            PlatformCertExpiryListener.noop());
    }

    public static WechatPaySettings settings() {
        return WechatPaySettings.defaults();
    }
}
