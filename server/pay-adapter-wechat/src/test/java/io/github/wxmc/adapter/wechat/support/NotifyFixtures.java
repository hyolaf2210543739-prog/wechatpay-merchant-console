package io.github.wxmc.adapter.wechat.support;

import io.github.wxmc.adapter.wechat.auth.WechatPayHeaders;
import io.github.wxmc.adapter.wechat.auth.WechatPaySigner;
import io.github.wxmc.domain.channel.RawNotify;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 回调报文夹具：用标准 {@code javax.crypto} 加密资源、用测试私钥签名（测试专用）。
 *
 * <p>加密特意<b>不</b>用被测代码或 SDK 实现，而是用 JDK 原生 AES/GCM：
 * 这样"能解开"才说明双方对 {@code nonce / associated_data / tag} 的理解一致，
 * 而不是自己跟自己对上。</p>
 */
public final class NotifyFixtures {

    public static final String ASSOCIATED_DATA = "transaction";
    public static final String RESOURCE_NONCE = "abcdefghijkl";
    public static final String HEADER_NONCE = "header-nonce-1234567890";
    public static final String SIGNATURE_TYPE = WechatPayHeaders.SCHEMA;

    private NotifyFixtures() {
    }

    /** 用 APIv3 密钥做 AEAD_AES_256_GCM 加密，返回 Base64 密文。 */
    public static String encrypt(String plaintext, String apiV3Key, String associatedData, String nonce) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(apiV3Key.getBytes(StandardCharsets.UTF_8), "AES"),
                new GCMParameterSpec(128, nonce.getBytes(StandardCharsets.UTF_8)));
            cipher.updateAAD(associatedData.getBytes(StandardCharsets.UTF_8));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ciphertext);
        } catch (Exception ex) {
            throw new IllegalStateException("构造回调解密夹具失败", ex);
        }
    }

    public static Builder builder(TestCertificates signer) {
        return new Builder(signer);
    }

    /** 回调报文构建器：逐项覆盖各失败场景所需的字段。 */
    public static final class Builder {

        private final TestCertificates signer;
        private String eventType = "TRANSACTION.SUCCESS";
        private String notificationId = "EV-20261206120000001";
        private String plaintext;
        private String associatedData = ASSOCIATED_DATA;
        private String payloadAssociatedData;
        private String resourceNonce = RESOURCE_NONCE;
        private String algorithm = "AEAD_AES_256_GCM";
        private String ciphertextOverride;
        private String bodyOverride;
        private Instant signedAt = Instant.parse("2026-12-06T00:00:00Z");
        private String timestampOverride;
        private String serialOverride;
        private String signatureOverride;
        private String signatureType = SIGNATURE_TYPE;
        private boolean omitSignature;
        private long merchantId = WechatTestFixtures.MERCHANT_ID;

        private Builder(TestCertificates signer) {
            this.signer = signer;
        }

        public Builder eventType(String value) {
            this.eventType = value;
            return this;
        }

        public Builder notificationId(String value) {
            this.notificationId = value;
            return this;
        }

        public Builder plaintext(String value) {
            this.plaintext = value;
            return this;
        }

        public Builder associatedData(String value) {
            this.associatedData = value;
            return this;
        }

        /**
         * 只改报文里声明的 associated_data，不改加密时实际使用的 AAD。
         * 用于模拟"报文被改动 / 生产端与消费端口径不一致"这类攻击场景。
         */
        public Builder payloadAssociatedData(String value) {
            this.payloadAssociatedData = value;
            return this;
        }

        public Builder ciphertext(String value) {
            this.ciphertextOverride = value;
            return this;
        }

        public Builder body(String value) {
            this.bodyOverride = value;
            return this;
        }

        public Builder signedAt(Instant value) {
            this.signedAt = value;
            return this;
        }

        public Builder timestamp(String value) {
            this.timestampOverride = value;
            return this;
        }

        public Builder serial(String value) {
            this.serialOverride = value;
            return this;
        }

        public Builder signature(String value) {
            this.signatureOverride = value;
            return this;
        }

        public Builder signatureType(String value) {
            this.signatureType = value;
            return this;
        }

        public Builder algorithm(String value) {
            this.algorithm = value;
            return this;
        }

        public Builder omitSignature() {
            this.omitSignature = true;
            return this;
        }

        public Builder merchantId(long value) {
            this.merchantId = value;
            return this;
        }

        public RawNotify build() {
            String ciphertext = ciphertextOverride != null
                ? ciphertextOverride
                : encrypt(plaintext, WechatTestFixtures.API_V3_KEY, associatedData, resourceNonce);
            String body = bodyOverride != null ? bodyOverride : envelopeJson(ciphertext);
            String timestamp = timestampOverride != null ? timestampOverride : String.valueOf(signedAt.getEpochSecond());
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put(WechatPayHeaders.WECHATPAY_TIMESTAMP, timestamp);
            headers.put(WechatPayHeaders.WECHATPAY_NONCE, HEADER_NONCE);
            headers.put(WechatPayHeaders.WECHATPAY_SERIAL,
                serialOverride != null ? serialOverride : signer.serialNo());
            headers.put(WechatPayHeaders.WECHATPAY_SIGNATURE_TYPE, signatureType);
            if (!omitSignature) {
                headers.put(WechatPayHeaders.WECHATPAY_SIGNATURE, signatureOverride != null
                    ? signatureOverride
                    : signer.sign(WechatPaySigner.buildNotifyMessage(timestamp, HEADER_NONCE, body)));
            }
            return new RawNotify(merchantId, headers, body.getBytes(StandardCharsets.UTF_8));
        }

        private String envelopeJson(String ciphertext) {
            return "{\"id\":\"" + notificationId + "\","
                + "\"create_time\":\"2026-12-06T12:00:00+08:00\","
                + "\"resource_type\":\"encrypt-resource\","
                + "\"event_type\":\"" + eventType + "\","
                + "\"summary\":\"支付成功\","
                + "\"resource\":{"
                + "\"original_type\":\"transaction\","
                + "\"algorithm\":\"" + algorithm + "\","
                + "\"ciphertext\":\"" + ciphertext + "\","
                + "\"associated_data\":\"" + (payloadAssociatedData == null ? associatedData : payloadAssociatedData)
                + "\","
                + "\"nonce\":\"" + resourceNonce + "\"}}";
        }
    }
}
