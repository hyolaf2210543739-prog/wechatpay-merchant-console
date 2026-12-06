package io.github.wxmc.application.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 小程序支付参数签名（{@code wx.requestPayment} 的 paySign）。
 *
 * <p>待签名串拼错一个字，真机就会报"支付验证签名失败"，而这类问题只在真机上才暴露，
 * 所以这里直接<b>验签</b>：能验通才说明拼串规则对。</p>
 */
class MiniProgramPaySignerTest {

    private final MiniProgramPaySigner signer = new MiniProgramPaySigner();

    @Test
    @DisplayName("paySign 可被公钥验签通过（appId\\ntimeStamp\\nnonceStr\\npackage\\n 拼串正确）")
    void paySignIsVerifiable() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();

        Map<String, String> params = signer.buildPayParams("wxapp123", "prepay-1", keyPair.getPrivate(),
            1_796_000_000L);

        assertThat(params).containsOnlyKeys("appId", "timeStamp", "nonceStr", "package", "signType", "paySign");
        assertThat(params.get("package")).isEqualTo("prepay_id=prepay-1");
        assertThat(params.get("timeStamp")).isEqualTo("1796000000");
        assertThat(params.get("signType")).isEqualTo("RSA");
        assertThat(params.get("nonceStr")).hasSize(32);

        String message = params.get("appId") + "\n" + params.get("timeStamp") + "\n" + params.get("nonceStr")
            + "\n" + params.get("package") + "\n";
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(keyPair.getPublic());
        verifier.update(message.getBytes(StandardCharsets.UTF_8));

        assertThat(verifier.verify(Base64.getDecoder().decode(params.get("paySign")))).isTrue();
    }

    @Test
    @DisplayName("每次生成的 nonceStr 不同（同一 prepay_id 重复调起也不能复用签名随机数）")
    void nonceIsUniquePerCall() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();

        String first = signer.buildPayParams("wxapp", "prepay-1", keyPair.getPrivate(), 1L).get("nonceStr");
        String second = signer.buildPayParams("wxapp", "prepay-1", keyPair.getPrivate(), 1L).get("nonceStr");

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    @DisplayName("入参缺失直接拒绝：不允许拿 null appId/prepayId 拼出一个“看起来能付”的参数")
    void missingArgumentsAreRejected() {
        assertThatThrownBy(() -> signer.buildPayParams(null, "prepay-1", null, 1L))
            .isInstanceOf(NullPointerException.class);
    }
}
