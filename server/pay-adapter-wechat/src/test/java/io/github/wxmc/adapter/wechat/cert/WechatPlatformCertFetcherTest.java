package io.github.wxmc.adapter.wechat.cert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.support.MockWechatHttpClient;
import io.github.wxmc.adapter.wechat.support.MutableClock;
import io.github.wxmc.adapter.wechat.support.NotifyFixtures;
import io.github.wxmc.adapter.wechat.support.TestCertificates;
import io.github.wxmc.adapter.wechat.support.WechatTestFixtures;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 平台证书拉取测试（{@code GET /v3/certificates} + AEAD 解密）。
 *
 * <p>平台证书是"信任链的起点"：解不出来 = 所有回调都验不了签；解错了（拿错密钥）
 * 却当成成功 = 更糟。所以这里覆盖成功解密、错误 APIv3 密钥、序列号被篡改、
 * 微信侧失败与空列表五种情况，全部用 Mock HTTP，不访问真实网络。</p>
 */
class WechatPlatformCertFetcherTest {

    private static final TestCertificates PLATFORM = TestCertificates.generate("WXMC-PLATFORM", 365);
    private static final TestCertificates MERCHANT = TestCertificates.generate("WXMC-MERCHANT", 365);
    private static final String CERT_NONCE = "certificate-nonce";

    private final MockWechatHttpClient http = new MockWechatHttpClient();
    private final MutableClock clock = MutableClock.at("2026-12-06T00:00:00Z");

    @Test
    @DisplayName("成功：解密并解析出平台证书，请求带签名头")
    void fetches_and_decrypts_platform_certificate() {
        http.enqueueJson(encryptedCertificateResponse(PLATFORM.serialNo(), WechatTestFixtures.API_V3_KEY));

        List<PlatformCertificate> certificates = fetcher(WechatTestFixtures.API_V3_KEY)
            .fetchCertificates(WechatTestFixtures.MERCHANT_ID);

        assertThat(certificates).hasSize(1);
        PlatformCertificate certificate = certificates.get(0);
        assertThat(certificate.serialNo()).isEqualTo(PLATFORM.serialNo());
        assertThat(certificate.certificate()).isEqualTo(PLATFORM.certificate());
        assertThat(certificate.isExpired(clock.instant())).isFalse();
        assertThat(http.lastRequest().url()).endsWith("/v3/certificates");
        assertThat(http.lastRequest().header("Authorization")).startsWith("WECHATPAY2-SHA256-RSA2048 ");
    }

    @Test
    @DisplayName("APIv3 密钥不对：判为证书非法（不可重试），提示多半是密钥配错")
    void wrong_api_v3_key_is_rejected() {
        http.enqueueJson(encryptedCertificateResponse(PLATFORM.serialNo(), WechatTestFixtures.API_V3_KEY));

        assertThatThrownBy(() -> fetcher("99999999999999999999999999999999")
            .fetchCertificates(WechatTestFixtures.MERCHANT_ID))
            .isInstanceOfSatisfying(PlatformCertificateException.class, ex -> {
                assertThat(ex.reason()).isEqualTo(PlatformCertificateException.Reason.INVALID_CERTIFICATE);
                assertThat(ex.retryable()).isFalse();
            });
    }

    @Test
    @DisplayName("声明序列号与证书自身序列号不一致：拒绝（报文/证书被动过的信号）")
    void mismatched_serial_is_rejected() {
        http.enqueueJson(encryptedCertificateResponse("DEADBEEF", WechatTestFixtures.API_V3_KEY));

        assertThatThrownBy(() -> fetcher(WechatTestFixtures.API_V3_KEY)
            .fetchCertificates(WechatTestFixtures.MERCHANT_ID))
            .isInstanceOfSatisfying(PlatformCertificateException.class, ex ->
                assertThat(ex.reason()).isEqualTo(PlatformCertificateException.Reason.INVALID_CERTIFICATE));
    }

    @Test
    @DisplayName("微信返回 5xx：判为可重试的拉取失败")
    void server_error_is_retryable() {
        http.enqueueStatus(503, "");

        assertThatThrownBy(() -> fetcher(WechatTestFixtures.API_V3_KEY)
            .fetchCertificates(WechatTestFixtures.MERCHANT_ID))
            .isInstanceOfSatisfying(PlatformCertificateException.class, ex -> {
                assertThat(ex.reason()).isEqualTo(PlatformCertificateException.Reason.FETCH_FAILED);
                assertThat(ex.retryable()).isTrue();
            });
    }

    @Test
    @DisplayName("证书列表为空：判为拉取失败（不能当成'没有证书也算成功'）")
    void empty_certificate_list_is_rejected() {
        http.enqueueJson("{\"data\":[]}");

        assertThatThrownBy(() -> fetcher(WechatTestFixtures.API_V3_KEY)
            .fetchCertificates(WechatTestFixtures.MERCHANT_ID))
            .isInstanceOfSatisfying(PlatformCertificateException.class, ex ->
                assertThat(ex.reason()).isEqualTo(PlatformCertificateException.Reason.FETCH_FAILED));
    }

    @Test
    @DisplayName("不支持的证书加密算法：拒绝")
    void unsupported_algorithm_is_rejected() {
        http.enqueueJson("{\"data\":[{\"serial_no\":\"" + PLATFORM.serialNo() + "\","
            + "\"encrypt_certificate\":{\"algorithm\":\"AES_128_CBC\",\"nonce\":\"n\","
            + "\"associated_data\":\"certificate\",\"ciphertext\":\"abc\"}}]}");

        assertThatThrownBy(() -> fetcher(WechatTestFixtures.API_V3_KEY)
            .fetchCertificates(WechatTestFixtures.MERCHANT_ID))
            .isInstanceOfSatisfying(PlatformCertificateException.class, ex ->
                assertThat(ex.reason()).isEqualTo(PlatformCertificateException.Reason.INVALID_CERTIFICATE));
    }

    @Test
    @DisplayName("网络失败：判为可重试")
    void transport_failure_is_retryable() {
        http.enqueueTransportFailure("NETWORK_TIMEOUT", true);

        assertThatThrownBy(() -> fetcher(WechatTestFixtures.API_V3_KEY)
            .fetchCertificates(WechatTestFixtures.MERCHANT_ID))
            .isInstanceOfSatisfying(PlatformCertificateException.class, ex ->
                assertThat(ex.retryable()).isTrue());
    }

    private WechatPlatformCertFetcher fetcher(String apiV3Key) {
        io.github.wxmc.adapter.wechat.credential.WechatMerchantCredential credential =
            new io.github.wxmc.adapter.wechat.credential.WechatMerchantCredential(
                WechatTestFixtures.MERCHANT_ID, WechatTestFixtures.MERCHANT_NO,
                io.github.wxmc.domain.merchant.MerchantType.NORMAL, MERCHANT.serialNo(),
                MERCHANT.privateKeyPem(), apiV3Key, WechatTestFixtures.APP_ID, "secret");
        return new WechatPlatformCertFetcher(merchantId -> credential, http, WechatPaySettings.defaults(), clock);
    }

    /** 构造与微信一致的响应：证书 PEM 用 APIv3 密钥 + associated_data=certificate 加密。 */
    private static String encryptedCertificateResponse(String serialNo, String apiV3Key) {
        String ciphertext = NotifyFixtures.encrypt(PLATFORM.certificatePem(), apiV3Key, "certificate", CERT_NONCE);
        return "{\"data\":[{\"serial_no\":\"" + serialNo + "\","
            + "\"effective_time\":\"2026-01-01T00:00:00+08:00\","
            + "\"expire_time\":\"2027-01-01T00:00:00+08:00\","
            + "\"encrypt_certificate\":{\"algorithm\":\"AEAD_AES_256_GCM\","
            + "\"nonce\":\"" + CERT_NONCE + "\",\"associated_data\":\"certificate\","
            + "\"ciphertext\":\"" + ciphertext + "\"}}]}";
    }
}
