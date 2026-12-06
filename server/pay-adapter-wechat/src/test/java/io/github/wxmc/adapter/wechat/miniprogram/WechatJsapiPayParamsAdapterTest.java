package io.github.wxmc.adapter.wechat.miniprogram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.wechat.credential.WechatMerchantCredential;
import io.github.wxmc.adapter.wechat.support.MutableClock;
import io.github.wxmc.adapter.wechat.support.TestCertificates;
import io.github.wxmc.adapter.wechat.support.WechatTestFixtures;
import io.github.wxmc.application.support.MiniProgramPaySigner;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.merchant.MerchantType;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@code wx.requestPayment} 参数生成测试。
 *
 * <p>参数错了用户直接付不了款，而且错误表现是"点支付没反应"或"appid 不一致"，
 * 因此这里逐项断言 6 个字段齐全、待签名串拼法与官方一致、篡改 package 后验签必须失败。</p>
 */
class WechatJsapiPayParamsAdapterTest {

    private static final TestCertificates MERCHANT = TestCertificates.generate("WXMC-MERCHANT", 365);
    private static final String APP_ID = "wx8888888888888888";
    private static final String PREPAY_ID = "wx201410272009395522657a690389285100";

    private final MutableClock clock = MutableClock.at("2026-12-06T00:00:00Z");

    @Test
    @DisplayName("生成 6 个字段，paySign 可用商户公钥验证")
    void builds_signable_pay_params() throws Exception {
        Map<String, String> params = adapter().buildPayParams(WechatTestFixtures.MERCHANT_ID, APP_ID, PREPAY_ID);

        assertThat(params).containsKeys("appId", "timeStamp", "nonceStr", "package", "signType", "paySign");
        assertThat(params.get("appId")).isEqualTo(APP_ID);
        assertThat(params.get("timeStamp")).isEqualTo(String.valueOf(clock.instant().getEpochSecond()));
        assertThat(params.get("package")).isEqualTo("prepay_id=" + PREPAY_ID);
        assertThat(params.get("signType")).isEqualTo("RSA");
        assertThat(params.get("nonceStr")).hasSize(32);
        assertThat(verify(params, params.get("package"))).as("paySign 必须能被商户公钥验证").isTrue();
    }

    @Test
    @DisplayName("篡改 package 后验签失败（签名确实覆盖了 package）")
    void tampered_package_fails_verification() throws Exception {
        Map<String, String> params = adapter().buildPayParams(WechatTestFixtures.MERCHANT_ID, APP_ID, PREPAY_ID);

        assertThat(verify(params, "prepay_id=wx-other")).isFalse();
    }

    @Test
    @DisplayName("appId 或 prepayId 为空：本地拒绝")
    void blank_inputs_are_rejected() {
        WechatJsapiPayParamsAdapter adapter = adapter();

        assertThatThrownBy(() -> adapter.buildPayParams(WechatTestFixtures.MERCHANT_ID, "", PREPAY_ID))
            .isInstanceOf(ChannelException.class);
        assertThatThrownBy(() -> adapter.buildPayParams(WechatTestFixtures.MERCHANT_ID, APP_ID, " "))
            .isInstanceOf(ChannelException.class);
    }

    @Test
    @DisplayName("商户私钥无法解析：抛类型化异常且不含密钥内容")
    void invalid_private_key_is_rejected() {
        WechatMerchantCredential broken = new WechatMerchantCredential(WechatTestFixtures.MERCHANT_ID,
            WechatTestFixtures.MERCHANT_NO, MerchantType.NORMAL, "S1", "not-a-pem",
            WechatTestFixtures.API_V3_KEY, APP_ID, "secret");
        WechatJsapiPayParamsAdapter adapter = new WechatJsapiPayParamsAdapter(merchantId -> broken, clock);

        assertThatThrownBy(() -> adapter.buildPayParams(WechatTestFixtures.MERCHANT_ID, APP_ID, PREPAY_ID))
            .isInstanceOfSatisfying(ChannelException.class, ex -> {
                assertThat(ex.channelCode()).isEqualTo("CREDENTIAL_INVALID");
                assertThat(ex.getMessage()).doesNotContain("BEGIN");
            });
    }

    private boolean verify(Map<String, String> params, String packageValue) throws Exception {
        String message = params.get("appId") + "\n" + params.get("timeStamp") + "\n" + params.get("nonceStr")
            + "\n" + packageValue + "\n";
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initVerify(MERCHANT.keyPair().getPublic());
        signature.update(message.getBytes(StandardCharsets.UTF_8));
        return signature.verify(Base64.getDecoder().decode(params.get("paySign")));
    }

    private WechatJsapiPayParamsAdapter adapter() {
        WechatMerchantCredential credential = WechatTestFixtures.credential(MERCHANT);
        return new WechatJsapiPayParamsAdapter(merchantId -> credential, clock, new MiniProgramPaySigner());
    }
}
