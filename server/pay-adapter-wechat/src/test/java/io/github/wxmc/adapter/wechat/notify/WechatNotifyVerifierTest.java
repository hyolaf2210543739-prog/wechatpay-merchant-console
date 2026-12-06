package io.github.wxmc.adapter.wechat.notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.wechat.cert.PlatformCertManager;
import io.github.wxmc.adapter.wechat.support.FakeCertificateSource;
import io.github.wxmc.adapter.wechat.support.MutableClock;
import io.github.wxmc.adapter.wechat.support.NotifyFixtures;
import io.github.wxmc.adapter.wechat.support.TestCertificates;
import io.github.wxmc.adapter.wechat.support.WechatTestFixtures;
import io.github.wxmc.domain.channel.NotifyEvent;
import io.github.wxmc.domain.channel.RawNotify;
import io.github.wxmc.domain.channel.TradeState;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 回调解密与验签测试（企划书 11.8 的 1~4 步）。
 *
 * <p>这些断言对应的都是"真出事会掉钱"的场景：验签被绕过、时间戳不校验导致重放、
 * 密文/AAD 被篡改仍被接受、超大报文把内存打满、未知序列号导致全站验签失败。</p>
 */
class WechatNotifyVerifierTest {

    private static final TestCertificates PLATFORM = TestCertificates.generate("WXMC-PLATFORM", 365);
    private static final Instant NOW = Instant.parse("2026-12-06T00:00:00Z");

    private static final String TRANSACTION_PLAINTEXT = "{\"mchid\":\"1900000109\",\"appid\":\"wx8888888888888888\","
        + "\"out_trade_no\":\"T20261206001\",\"transaction_id\":\"4200000001202612060001\","
        + "\"trade_type\":\"JSAPI\",\"trade_state\":\"SUCCESS\",\"trade_state_desc\":\"支付成功\","
        + "\"success_time\":\"2026-12-06T07:59:00+08:00\","
        + "\"payer\":{\"openid\":\"oUpF8uMuAJO_M2pxb1Q9zNjWeS6o\"},"
        + "\"amount\":{\"total\":12345,\"payer_total\":12000,\"currency\":\"CNY\",\"payer_currency\":\"CNY\"}}";

    private final MutableClock clock = new MutableClock(NOW);

    @Test
    @DisplayName("验签 + 解密 + 标准化：字段与金额分毫不差")
    void parses_payment_notification() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        RawNotify raw = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT).build();

        NotifyEvent event = verifier.parse(raw);

        assertThat(event.merchantId()).isEqualTo(WechatTestFixtures.MERCHANT_ID);
        assertThat(event.eventType()).isEqualTo("TRANSACTION.SUCCESS");
        assertThat(event.resourceId()).isEqualTo("EV-20261206120000001");
        assertThat(event.outTradeNo()).isEqualTo("T20261206001");
        assertThat(event.transactionId()).isEqualTo("4200000001202612060001");
        assertThat(event.tradeState()).isEqualTo(TradeState.SUCCESS);
        assertThat(event.amount().cents()).isEqualTo(12345);
        assertThat(event.paidAmount().cents()).isEqualTo(12000);
        assertThat(event.refundAmount().isZero()).isTrue();
        assertThat(event.payerOpenId()).isEqualTo("oUpF8uMuAJO_M2pxb1Q9zNjWeS6o");
        assertThat(event.occurredAt()).isEqualTo(Instant.parse("2026-12-05T23:59:00Z"));
        assertThat(event.rawJson()).isEqualTo(raw.bodyAsString());
        assertThat(event.decryptedJson()).isEqualTo(TRANSACTION_PLAINTEXT);
        assertThat(event.isPaymentEvent()).isTrue();
        assertThat(event.isRefundEvent()).isFalse();
    }

    @Test
    @DisplayName("dedupKey = eventType + 业务单号 + 通知id（四道闸第 2 道）")
    void dedup_key_is_stable_and_business_scoped() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        NotifyEvent event = verifier.parse(
            NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT).build());
        NotifyEvent repeated = verifier.parse(
            NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT).build());

        assertThat(event.dedupKey()).isEqualTo("TRANSACTION.SUCCESS:T20261206001:EV-20261206120000001");
        assertThat(repeated.dedupKey()).isEqualTo(event.dedupKey());
    }

    @Test
    @DisplayName("退款回调：out_refund_no 与退款金额被正确取出")
    void parses_refund_notification() {
        String plaintext = "{\"mchid\":\"1900000109\",\"out_trade_no\":\"T20261206001\","
            + "\"transaction_id\":\"4200000001202612060001\",\"out_refund_no\":\"R20261206001\","
            + "\"refund_id\":\"5030000001202612060001\",\"refund_status\":\"SUCCESS\","
            + "\"success_time\":\"2026-12-06T08:10:00+08:00\","
            + "\"amount\":{\"total\":12345,\"refund\":5000,\"payer_total\":12000,\"payer_refund\":5000}}";
        WechatNotifyVerifier verifier = verifier(PLATFORM);

        NotifyEvent event = verifier.parse(NotifyFixtures.builder(PLATFORM)
            .eventType("REFUND.SUCCESS").plaintext(plaintext).build());

        assertThat(event.isRefundEvent()).isTrue();
        assertThat(event.outRefundNo()).isEqualTo("R20261206001");
        assertThat(event.tradeState()).isEqualTo(TradeState.REFUND);
        assertThat(event.refundAmount().cents()).isEqualTo(5000);
        assertThat(event.amount().cents()).isEqualTo(12345);
        assertThat(event.dedupKey()).startsWith("REFUND.SUCCESS:R20261206001:");
    }

    @Test
    @DisplayName("报文超过 64KB 直接拒收（先看大小，再谈验签）")
    void oversized_body_is_rejected() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        byte[] body = new byte[RawNotify.MAX_BODY_BYTES + 1];
        RawNotify raw = new RawNotify(WechatTestFixtures.MERCHANT_ID,
            NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT).build().headers(), body);

        assertThatThrownBy(() -> verifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex -> {
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.BODY_TOO_LARGE);
                assertThat(ex.httpStatus()).isEqualTo(413);
            });
    }

    @Test
    @DisplayName("时间戳超出 ±5 分钟窗口拒收（防重放）")
    void stale_timestamp_is_rejected() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        RawNotify old = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT)
            .signedAt(NOW.minus(Duration.ofMinutes(6))).build();
        RawNotify future = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT)
            .signedAt(NOW.plus(Duration.ofMinutes(6))).build();

        assertThatThrownBy(() -> verifier.parse(old))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex ->
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.TIMESTAMP_OUT_OF_WINDOW));
        assertThatThrownBy(() -> verifier.parse(future))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex ->
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.TIMESTAMP_OUT_OF_WINDOW));
    }

    @Test
    @DisplayName("窗口内的边界时间戳可以通过（4 分 59 秒）")
    void timestamp_within_window_is_accepted() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);

        NotifyEvent event = verifier.parse(NotifyFixtures.builder(PLATFORM)
            .plaintext(TRANSACTION_PLAINTEXT)
            .signedAt(NOW.minus(Duration.ofSeconds(299))).build());

        assertThat(event.tradeState()).isEqualTo(TradeState.SUCCESS);
    }

    @Test
    @DisplayName("报文被篡改（签名对不上）拒收")
    void tampered_body_is_rejected() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        RawNotify original = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT).build();
        String tampered = original.bodyAsString().replace("EV-20261206120000001", "EV-20261206120000002");
        RawNotify raw = new RawNotify(WechatTestFixtures.MERCHANT_ID, original.headers(),
            tampered.getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> verifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex -> {
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.SIGNATURE_INVALID);
                assertThat(ex.httpStatus()).isEqualTo(401);
            });
    }

    @Test
    @DisplayName("密文被篡改（AEAD tag 校验失败）拒收")
    void tampered_ciphertext_is_rejected() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        String ciphertext = NotifyFixtures.encrypt(TRANSACTION_PLAINTEXT, WechatTestFixtures.API_V3_KEY,
            NotifyFixtures.ASSOCIATED_DATA, NotifyFixtures.RESOURCE_NONCE);
        String tampered = (ciphertext.charAt(0) == 'A' ? "B" : "A") + ciphertext.substring(1);
        RawNotify raw = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT)
            .ciphertext(tampered).build();

        assertThatThrownBy(() -> verifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex ->
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.DECRYPT_FAILED));
    }

    @Test
    @DisplayName("associated_data 被篡改（AEAD 附加数据校验失败）拒收")
    void tampered_associated_data_is_rejected() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        // 加密时用的是 transaction，报文里却声明成 not-transaction：AEAD 附加数据校验必须拦住。
        RawNotify raw = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT)
            .payloadAssociatedData("not-transaction").build();

        assertThatThrownBy(() -> verifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex ->
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.DECRYPT_FAILED));
    }

    @Test
    @DisplayName("缺少签名头拒收")
    void missing_signature_header_is_rejected() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        RawNotify raw = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT).omitSignature().build();

        assertThatThrownBy(() -> verifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex ->
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.MISSING_HEADER));
    }

    @Test
    @DisplayName("非数字时间戳拒收")
    void malformed_timestamp_is_rejected() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        RawNotify raw = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT)
            .timestamp("not-a-timestamp").build();

        assertThatThrownBy(() -> verifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex ->
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.MALFORMED_HEADER));
    }

    @Test
    @DisplayName("签名方案不是 WECHATPAY2-SHA256-RSA2048 拒收")
    void unsupported_signature_type_is_rejected() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        RawNotify raw = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT)
            .signatureType("WECHATPAY/SHA1").build();

        assertThatThrownBy(() -> verifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex ->
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.UNSUPPORTED_SIGNATURE_TYPE));
    }

    @Test
    @DisplayName("不支持的 resource 加密算法拒收")
    void unsupported_algorithm_is_rejected() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        RawNotify raw = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT)
            .algorithm("AES_128_CBC").build();

        assertThatThrownBy(() -> verifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex ->
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.UNSUPPORTED_ALGORITHM));
    }

    @Test
    @DisplayName("报文不是 JSON 拒收")
    void malformed_payload_is_rejected() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        RawNotify raw = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT).body("not-json").build();

        assertThatThrownBy(() -> verifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex ->
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.MALFORMED_PAYLOAD));
    }

    @Test
    @DisplayName("未知序列号：强制刷新一次平台证书后验签成功")
    void unknown_serial_triggers_certificate_refresh() {
        TestCertificates rotated = TestCertificates.generate("WXMC-PLATFORM-ROTATED", 365);
        FakeCertificateSource source = new FakeCertificateSource(
            List.of(WechatTestFixtures.platformCertificate(PLATFORM)));
        PlatformCertManager manager = WechatTestFixtures.certManager(source, clock);
        WechatNotifyVerifier verifier = new WechatNotifyVerifier(manager, WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.API_V3_KEY, clock, Duration.ofMinutes(5));
        RawNotify raw = NotifyFixtures.builder(rotated).plaintext(TRANSACTION_PLAINTEXT).build();
        assertThat(source.fetchCount()).as("尚未拉取过证书").isZero();

        // 模拟"凌晨换证"：缓存里只有旧证书，微信侧此时已经公布新证书。
        source.update(List.of(WechatTestFixtures.platformCertificate(PLATFORM),
            WechatTestFixtures.platformCertificate(rotated)));
        NotifyEvent event = verifier.parse(raw);

        assertThat(event.tradeState()).isEqualTo(TradeState.SUCCESS);
        assertThat(source.fetchCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("平台证书不可用：返回 503 语义（让微信重试，而不是回 200 丢单）")
    void unavailable_certificate_maps_to_503() {
        FakeCertificateSource source = new FakeCertificateSource(List.of())
            .failWith(new io.github.wxmc.adapter.wechat.cert.PlatformCertificateException(
                io.github.wxmc.adapter.wechat.cert.PlatformCertificateException.Reason.FETCH_FAILED,
                "模拟拉取失败", true));
        PlatformCertManager manager = WechatTestFixtures.certManager(source, clock);
        WechatNotifyVerifier verifier = new WechatNotifyVerifier(manager, WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.API_V3_KEY, clock, Duration.ofMinutes(5));
        RawNotify raw = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT).build();

        assertThatThrownBy(() -> verifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex -> {
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.PLATFORM_CERT_UNAVAILABLE);
                assertThat(ex.httpStatus()).isEqualTo(503);
            });
    }

    @Test
    @DisplayName("回调被路由到错误商户时拒收")
    void merchant_mismatch_is_rejected() {
        WechatNotifyVerifier verifier = verifier(PLATFORM);
        RawNotify raw = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT)
            .merchantId(999L).build();

        assertThatThrownBy(() -> verifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex ->
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.MERCHANT_MISMATCH));
    }

    @Test
    @DisplayName("用错误的 APIv3 密钥构造验签器时，解密必然失败（防止密钥配错被静默接受）")
    void wrong_api_v3_key_cannot_decrypt() {
        PlatformCertManager manager = WechatTestFixtures.certManager(
            new FakeCertificateSource(List.of(WechatTestFixtures.platformCertificate(PLATFORM))), clock);
        WechatNotifyVerifier wrongKeyVerifier = new WechatNotifyVerifier(manager, WechatTestFixtures.MERCHANT_ID,
            "99999999999999999999999999999999", clock, Duration.ofMinutes(5));
        RawNotify raw = NotifyFixtures.builder(PLATFORM).plaintext(TRANSACTION_PLAINTEXT).build();

        assertThatThrownBy(() -> wrongKeyVerifier.parse(raw))
            .isInstanceOfSatisfying(NotifyVerificationException.class, ex ->
                assertThat(ex.reason()).isEqualTo(NotifyVerificationException.Reason.DECRYPT_FAILED));
    }

    private WechatNotifyVerifier verifier(TestCertificates platform) {
        PlatformCertManager manager = WechatTestFixtures.certManager(
            new FakeCertificateSource(List.of(WechatTestFixtures.platformCertificate(platform))), clock);
        return new WechatNotifyVerifier(manager, WechatTestFixtures.MERCHANT_ID, WechatTestFixtures.API_V3_KEY,
            clock, Duration.ofMinutes(5));
    }
}
