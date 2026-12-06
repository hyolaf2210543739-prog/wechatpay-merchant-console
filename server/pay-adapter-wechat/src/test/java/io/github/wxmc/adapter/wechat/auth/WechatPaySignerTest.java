package io.github.wxmc.adapter.wechat.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.wechat.pay.java.core.auth.WechatPay2Credential;
import com.wechat.pay.java.core.cipher.RSASigner;
import com.wechat.pay.java.core.cipher.RSAVerifier;
import io.github.wxmc.adapter.wechat.support.MutableClock;
import io.github.wxmc.adapter.wechat.support.TestCertificates;
import io.github.wxmc.domain.channel.ChannelException;
import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 签名与验签测试。
 *
 * <p>重点不是"能签能验"，而是<b>待签名串的形态</b>：一个多余/缺失的换行，
 * 就会让所有请求在线上得到 401，而本地"自己签自己验"却完全正常。
 * 因此这里用官方 SDK 生成 Authorization 头，反推我们的拼串是否与官方逐字节一致。</p>
 */
class WechatPaySignerTest {

    private static final TestCertificates MERCHANT = TestCertificates.generate("WXMC-MERCHANT", 365);
    private static final String SCHEMA_PREFIX = "WECHATPAY2-SHA256-RSA2048 ";

    @Test
    @DisplayName("待签名串严格按 method\\nurl\\ntimestamp\\nnonce\\nbody\\n 拼接")
    void canonical_request_message_format() {
        String message = WechatPaySigner.buildRequestMessage("GET", "/v3/certificates", 1_700_000_000L, "nonce-1", "");

        assertThat(message).isEqualTo("GET\n/v3/certificates\n1700000000\nnonce-1\n\n");
    }

    @Test
    @DisplayName("待签名串保留 query 且不做 URL 重编码")
    void canonical_message_keeps_query_string() {
        String message = WechatPaySigner.buildRequestMessage("POST",
            "/v3/pay/partner/transactions/out-trade-no/T1?sp_mchid=1900000200&sub_mchid=1900000109", 1L, "n",
            "{\"a\":1}");

        assertThat(message).isEqualTo("POST\n/v3/pay/partner/transactions/out-trade-no/T1"
            + "?sp_mchid=1900000200&sub_mchid=1900000109\n1\nn\n{\"a\":1}\n");
    }

    @Test
    @DisplayName("回调/应答待签名串为 timestamp\\nnonce\\nbody\\n")
    void canonical_notify_message_format() {
        assertThat(WechatPaySigner.buildNotifyMessage("1700000000", "abc", "{\"id\":\"1\"}"))
            .isEqualTo("1700000000\nabc\n{\"id\":\"1\"}\n");
    }

    @Test
    @DisplayName("签名可被同一公钥验证，篡改报文后验签失败")
    void sign_then_verify_and_reject_tampered() {
        WechatPaySigner signer = signer();
        String message = WechatPaySigner.buildRequestMessage("POST", "/v3/pay/transactions/jsapi", 1_700_000_000L,
            "nonce", "{\"amount\":{\"total\":100}}");

        String signature = signer.sign(message);

        assertThat(WechatPaySigner.verify(message, signature, MERCHANT.keyPair().getPublic())).isTrue();
        assertThat(WechatPaySigner.verify(message.replace("100", "999"), signature,
            MERCHANT.keyPair().getPublic())).isFalse();
    }

    @Test
    @DisplayName("换一把公钥验签失败（防止拿错证书却以为验过了）")
    void verify_fails_with_other_public_key() {
        TestCertificates other = TestCertificates.generate("WXMC-OTHER", 30);
        String message = "GET\n/v3/certificates\n1\nn\n\n";

        String signature = signer().sign(message);

        assertThat(WechatPaySigner.verify(message, signature, other.keyPair().getPublic())).isFalse();
    }

    @Test
    @DisplayName("Authorization 头包含全部字段且签名可验证")
    void authorization_header_contains_all_parts() {
        WechatPaySigner signer = signer();
        String header = signer.authorizationHeader("GET", "/v3/certificates", "", 1_700_000_000L, "fixed-nonce");

        assertThat(header).startsWith(SCHEMA_PREFIX);
        assertThat(headerParam(header, "mchid")).isEqualTo("1900000109");
        assertThat(headerParam(header, "nonce_str")).isEqualTo("fixed-nonce");
        assertThat(headerParam(header, "timestamp")).isEqualTo("1700000000");
        assertThat(headerParam(header, "serial_no")).isEqualTo(MERCHANT.serialNo());
        String expectedMessage = WechatPaySigner.buildRequestMessage("GET", "/v3/certificates", 1_700_000_000L,
            "fixed-nonce", "");
        assertThat(WechatPaySigner.verify(expectedMessage, headerParam(header, "signature"),
            MERCHANT.keyPair().getPublic()))
            .as("签名必须是对规范待签名串的有效签名")
            .isTrue();
    }

    @Test
    @DisplayName("与官方 SDK 的 Authorization 头交叉验证：待签名串逐字节一致")
    void canonical_message_is_identical_to_official_sdk() {
        String path = "/v3/pay/transactions/out-trade-no/T20261206001?mchid=1900000109";
        RSASigner sdkSigner = new RSASigner("SHA256withRSA", MERCHANT.keyPair().getPrivate());
        WechatPay2Credential sdkCredential = new WechatPay2Credential("1900000109", sdkSigner);

        String sdkHeader = sdkCredential.getAuthorization(
            URI.create("https://api.mch.weixin.qq.com" + path), "GET", "");
        assertThat(sdkHeader).startsWith(SCHEMA_PREFIX);
        String sdkSignature = headerParam(sdkHeader, "signature");
        String sdkNonce = headerParam(sdkHeader, "nonce_str");
        String sdkTimestamp = headerParam(sdkHeader, "timestamp");
        assertThat(sdkSignature).isNotBlank();

        // 用 SDK 头里的 nonce/timestamp 拼出我们自己的待签名串，签名只能对同一串成立。
        String ourMessage = WechatPaySigner.buildRequestMessage("GET", path, Long.parseLong(sdkTimestamp), sdkNonce, "");
        assertThat(WechatPaySigner.verify(ourMessage, sdkSignature, MERCHANT.keyPair().getPublic()))
            .as("本类拼出的待签名串必须与官方 SDK 一致，否则线上会全部 401")
            .isTrue();
        RSAVerifier sdkVerifier = new RSAVerifier(MERCHANT.keyPair().getPublic(), "SHA256withRSA");
        assertThat(sdkVerifier.verify("SHA256withRSA", ourMessage, sdkSignature))
            .as("官方验签器同样认可本类拼出的串")
            .isTrue();
    }

    @Test
    @DisplayName("完整 URL 会被拒绝：待签名串只能含 path+query")
    void url_with_scheme_is_rejected() {
        assertThatThrownBy(() -> WechatPaySigner.buildRequestMessage("GET",
            "https://api.mch.weixin.qq.com/v3/certificates", 1L, "n", ""))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("path+query");
    }

    @Test
    @DisplayName("相对路径必须以 / 开头")
    void url_without_leading_slash_is_rejected() {
        assertThatThrownBy(() -> WechatPaySigner.buildRequestMessage("GET", "v3/certificates", 1L, "n", ""))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("从 PEM 构造签名器；非法 PEM 抛类型化异常且不泄露内容")
    void from_pem_roundtrip_and_invalid_pem() {
        WechatPaySigner signer = WechatPaySigner.fromPrivateKeyPem("1900000109", MERCHANT.serialNo(),
            MERCHANT.privateKeyPem());
        String message = "GET\n/v3/certificates\n1\nn\n\n";
        assertThat(WechatPaySigner.verify(message, signer.sign(message), MERCHANT.keyPair().getPublic())).isTrue();

        assertThatThrownBy(() -> WechatPaySigner.fromPrivateKeyPem("1900000109", "S1", "not-a-pem"))
            .isInstanceOf(ChannelException.class)
            .hasMessageContaining("私钥解析失败");
    }

    @Test
    @DisplayName("随机串与时间戳可注入，便于问题复现")
    void nonce_and_clock_are_injectable() {
        MutableClock clock = MutableClock.at("2026-12-06T00:00:00Z");
        WechatPaySigner signer = new WechatPaySigner("1900000109", MERCHANT.serialNo(),
            MERCHANT.keyPair().getPrivate(), () -> "fixed-nonce", clock);

        String header = signer.authorizationHeader("GET", "/v3/certificates", "");

        assertThat(header).contains("nonce_str=\"fixed-nonce\"")
            .contains("timestamp=\"" + clock.instant().getEpochSecond() + "\"");
    }

    /** 按名提取 Authorization 头里的引号值（不依赖字段顺序）。 */
    private static String headerParam(String header, String name) {
        Matcher matcher = Pattern.compile(name + "=\"([^\"]*)\"").matcher(header);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static WechatPaySigner signer() {
        return new WechatPaySigner("1900000109", MERCHANT.serialNo(), MERCHANT.keyPair().getPrivate(),
            () -> "nonce", MutableClock.at("2026-12-06T00:00:00Z"));
    }
}
