package io.github.wxmc.adapter.wechat.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wechat.pay.java.core.cipher.AeadAesCipher;
import io.github.wxmc.adapter.wechat.api.WechatTradeStates;
import io.github.wxmc.adapter.wechat.auth.WechatPayHeaders;
import io.github.wxmc.adapter.wechat.auth.WechatPaySigner;
import io.github.wxmc.adapter.wechat.cert.PlatformCertManager;
import io.github.wxmc.adapter.wechat.cert.PlatformCertificateException;
import io.github.wxmc.domain.channel.NotifyEvent;
import io.github.wxmc.domain.channel.RawNotify;
import io.github.wxmc.domain.channel.TradeState;
import io.github.wxmc.domain.money.Money;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 微信支付回调「验签 + 解密 + 标准化」（企划书 11.8 的 1~4 步）。
 *
 * <p>处理顺序是<b>固定的</b>，且每一步失败都抛 {@link NotifyVerificationException}
 * （带原因与建议 HTTP 状态码）：</p>
 * <ol>
 *   <li>报文大小 ≤ 64KB（先看大小，避免为一个 10MB 的伪造报文做 RSA 验签）；</li>
 *   <li>时间戳 ±5 分钟（防重放）与签名头完整性；</li>
 *   <li>按 {@code Wechatpay-Serial} 取平台证书验签（未命中会强制刷新一次，见
 *       {@link PlatformCertManager}）；</li>
 *   <li>{@code AEAD_AES_256_GCM} 解密，校验 {@code associated_data}/{@code nonce}/tag；</li>
 *   <li>标准化成 domain 的 {@link NotifyEvent}（含 dedupKey，四道闸第 2 道）。</li>
 * </ol>
 *
 * <p><b>解密为什么用 SDK 的 {@code AeadAesCipher}</b>：AEAD 的附加数据、nonce 顺序与
 * tag 截断长度太容易写错，而 SDK 的实现与微信官方一致；本模块的单测还会用
 * {@code javax.crypto} 独立实现做交叉验证（见 {@code WechatNotifyVerifierTest}），
 * 保证"加密->解密"能对上而不是自己跟自己对上。</p>
 */
public final class WechatNotifyVerifier {

    private static final Logger LOG = LoggerFactory.getLogger(WechatNotifyVerifier.class);
    private static final String ALGORITHM_AEAD = "AEAD_AES_256_GCM";

    private final PlatformCertManager certManager;
    private final long merchantId;
    private final String apiV3Key;
    private final Clock clock;
    private final Duration timestampTolerance;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public WechatNotifyVerifier(PlatformCertManager certManager, long merchantId, String apiV3Key,
                                Clock clock, Duration timestampTolerance) {
        this.certManager = Objects.requireNonNull(certManager, "certManager");
        this.merchantId = merchantId;
        if (apiV3Key == null || apiV3Key.length() != 32) {
            throw new IllegalArgumentException("APIv3 密钥必须是 32 个字符");
        }
        this.apiV3Key = apiV3Key;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.timestampTolerance = Objects.requireNonNull(timestampTolerance, "timestampTolerance");
    }

    /** 校验收到的回调是否确实属于本实例负责的商户。 */
    public long merchantId() {
        return merchantId;
    }

    /**
     * 解析回调。
     *
     * @throws NotifyVerificationException 任何一步校验失败（含证书不可用）
     */
    public NotifyEvent parse(RawNotify raw) {
        Objects.requireNonNull(raw, "raw");
        requireMerchant(raw);
        requireWithinSizeLimit(raw);
        String timestamp = requireHeader(raw, WechatPayHeaders.WECHATPAY_TIMESTAMP);
        String nonce = requireHeader(raw, WechatPayHeaders.WECHATPAY_NONCE);
        String signature = requireHeader(raw, WechatPayHeaders.WECHATPAY_SIGNATURE);
        String serial = requireHeader(raw, WechatPayHeaders.WECHATPAY_SERIAL);
        requireSignatureType(raw);
        long timestampSeconds = parseTimestamp(timestamp);
        requireFreshTimestamp(timestampSeconds);

        String body = raw.bodyAsString();
        X509Certificate certificate = certificateFor(serial);
        String message = WechatPaySigner.buildNotifyMessage(timestamp, nonce, body);
        if (!WechatPaySigner.verify(message, signature, certificate.getPublicKey())) {
            LOG.warn("回调验签失败 merchantId={} serial={}", merchantId, serial);
            throw new NotifyVerificationException(NotifyVerificationException.Reason.SIGNATURE_INVALID,
                "serial=" + serial);
        }

        JsonNode envelope = parseJson(body, "回调报文");
        String eventType = text(envelope, "event_type");
        String resourceId = text(envelope, "id");
        JsonNode resource = envelope.path("resource");
        String plaintext = decryptResource(resource);
        JsonNode payload = parseJson(plaintext, "回调明文");

        String outTradeNo = text(payload, "out_trade_no");
        String transactionId = text(payload, "transaction_id");
        String outRefundNo = text(payload, "out_refund_no");
        JsonNode amount = payload.path("amount");
        Money total = moneyOf(amount, "total");
        Money paid = moneyOf(amount, "payer_total");
        Money refund = moneyOf(amount, "refund");
        TradeState tradeState = resolveTradeState(eventType, payload);
        String payerOpenId = payload.path("payer").path("openid").asText(null);
        Instant occurredAt = resolveOccurredAt(payload, envelope);

        String dedupKey = buildDedupKey(eventType, outRefundNo != null ? outRefundNo : outTradeNo, resourceId);
        LOG.info("回调解析成功 merchantId={} eventType={} outTradeNo={} state={}", merchantId, eventType,
            outTradeNo, tradeState);
        return new NotifyEvent(merchantId, dedupKey, eventType, resourceId, outTradeNo, transactionId,
            outRefundNo, tradeState, total, refund, paid, payerOpenId, occurredAt, body, plaintext);
    }

    private void requireMerchant(RawNotify raw) {
        if (raw.merchantId() != merchantId) {
            throw new NotifyVerificationException(NotifyVerificationException.Reason.MERCHANT_MISMATCH,
                "expected=" + merchantId + " actual=" + raw.merchantId());
        }
    }

    private static void requireWithinSizeLimit(RawNotify raw) {
        if (!raw.withinSizeLimit()) {
            throw new NotifyVerificationException(NotifyVerificationException.Reason.BODY_TOO_LARGE,
                "size=" + raw.body().length + " limit=" + RawNotify.MAX_BODY_BYTES);
        }
    }

    private static String requireHeader(RawNotify raw, String name) {
        String value = raw.header(name);
        if (value == null || value.isBlank()) {
            throw new NotifyVerificationException(NotifyVerificationException.Reason.MISSING_HEADER, name);
        }
        return value;
    }

    private void requireSignatureType(RawNotify raw) {
        String signatureType = raw.header(WechatPayHeaders.WECHATPAY_SIGNATURE_TYPE);
        if (signatureType != null && !signatureType.isBlank()
            && !WechatPayHeaders.SCHEMA.equalsIgnoreCase(signatureType)) {
            throw new NotifyVerificationException(NotifyVerificationException.Reason.UNSUPPORTED_SIGNATURE_TYPE,
                signatureType);
        }
    }

    private static long parseTimestamp(String timestamp) {
        try {
            return Long.parseLong(timestamp.trim());
        } catch (NumberFormatException ex) {
            throw new NotifyVerificationException(NotifyVerificationException.Reason.MALFORMED_HEADER,
                "timestamp=" + timestamp, ex);
        }
    }

    private void requireFreshTimestamp(long timestampSeconds) {
        Instant now = clock.instant();
        Duration skew = Duration.between(Instant.ofEpochSecond(timestampSeconds), now).abs();
        if (skew.compareTo(timestampTolerance) > 0) {
            throw new NotifyVerificationException(NotifyVerificationException.Reason.TIMESTAMP_OUT_OF_WINDOW,
                "skewSeconds=" + skew.toSeconds() + " toleranceSeconds=" + timestampTolerance.toSeconds());
        }
    }

    private X509Certificate certificateFor(String serial) {
        try {
            return certManager.requireCertificate(merchantId, serial);
        } catch (PlatformCertificateException ex) {
            // 包成回调语义的 503：让微信重试，而不是回 200 丢单。
            throw new NotifyVerificationException(NotifyVerificationException.Reason.PLATFORM_CERT_UNAVAILABLE,
                ex.getMessage(), ex);
        }
    }

    private String decryptResource(JsonNode resource) {
        if (resource.isMissingNode() || resource.isNull()) {
            throw new NotifyVerificationException(NotifyVerificationException.Reason.MALFORMED_PAYLOAD,
                "缺少 resource");
        }
        String algorithm = resource.path("algorithm").asText("");
        if (!ALGORITHM_AEAD.equals(algorithm)) {
            throw new NotifyVerificationException(NotifyVerificationException.Reason.UNSUPPORTED_ALGORITHM, algorithm);
        }
        String associatedData = resource.path("associated_data").asText("");
        String nonce = resource.path("nonce").asText("");
        String ciphertext = resource.path("ciphertext").asText("");
        if (nonce.isBlank() || ciphertext.isBlank()) {
            throw new NotifyVerificationException(NotifyVerificationException.Reason.MALFORMED_PAYLOAD,
                "resource 缺少 nonce/ciphertext");
        }
        try {
            AeadAesCipher cipher = new AeadAesCipher(apiV3Key.getBytes(StandardCharsets.UTF_8));
            // SDK 的 decrypt(associatedData, nonce, ciphertext) 直接返回 UTF-8 明文串；
            // AEAD tag 校验失败会抛 DecryptionException（RuntimeException），在下面统一转成类型化异常。
            return cipher.decrypt(associatedData.getBytes(StandardCharsets.UTF_8),
                nonce.getBytes(StandardCharsets.UTF_8), Base64.getDecoder().decode(ciphertext));
        } catch (RuntimeException ex) {
            // 包含 AEAD tag 校验失败（associated_data/nonce/密文被篡改）与 base64 错误。
            throw new NotifyVerificationException(NotifyVerificationException.Reason.DECRYPT_FAILED,
                "associatedData/nonce/ciphertext 校验失败", ex);
        }
    }

    private JsonNode parseJson(String body, String what) {
        try {
            JsonNode node = objectMapper.readTree(body);
            if (node == null || !node.isObject()) {
                throw new NotifyVerificationException(NotifyVerificationException.Reason.MALFORMED_PAYLOAD,
                    what + " 不是 JSON 对象");
            }
            return node;
        } catch (IOException ex) {
            throw new NotifyVerificationException(NotifyVerificationException.Reason.MALFORMED_PAYLOAD,
                what + " 不是合法 JSON", ex);
        }
    }

    /**
     * 交易事件用 {@code trade_state}；退款事件本身没有交易状态，
     * 只有 {@code refund_status}，退化为"退款成功 → {@link TradeState#REFUND}，其余 → UNKNOWN"。
     *
     * <p>这是 domain 契约的一处信息缺口（{@code NotifyEvent} 没有 {@code refundState} 字段）；
     * 适配层不擅自改契约，改为保守映射 + 保留 {@code decryptedJson}，
     * 已在交付报告里作为"建议的契约变更"列出。</p>
     */
    private static TradeState resolveTradeState(String eventType, JsonNode payload) {
        String tradeState = payload.path("trade_state").asText(null);
        if (tradeState != null && !tradeState.isBlank()) {
            return WechatTradeStates.toTradeState(tradeState);
        }
        String refundStatus = payload.path("refund_status").asText(null);
        if (refundStatus != null && !refundStatus.isBlank()) {
            return "SUCCESS".equalsIgnoreCase(refundStatus) ? TradeState.REFUND : TradeState.UNKNOWN;
        }
        if (eventType != null && eventType.startsWith("TRANSACTION.") && eventType.endsWith(".SUCCESS")) {
            return TradeState.SUCCESS;
        }
        return TradeState.UNKNOWN;
    }

    private static Instant resolveOccurredAt(JsonNode payload, JsonNode envelope) {
        String successTime = payload.path("success_time").asText(null);
        if (successTime != null && !successTime.isBlank()) {
            return parseOffsetDateTime(successTime);
        }
        String createTime = envelope.path("create_time").asText(null);
        return createTime == null || createTime.isBlank() ? null : parseOffsetDateTime(createTime);
    }

    private static Instant parseOffsetDateTime(String value) {
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static Money moneyOf(JsonNode amount, String field) {
        JsonNode node = amount.path(field);
        return node.isMissingNode() || node.isNull() ? Money.ZERO : Money.ofCents(node.asLong());
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() || value.asText().isBlank() ? null : value.asText();
    }

    /**
     * 幂等键：{@code eventType + 业务单号 + 通知id}。
     *
     * <p>为什么不用通知 {@code id} 单独做键：微信的 {@code id} 是"通知投递"的标识，
     * 而业务上真正要防的是"同一笔交易/退款被处理两次"。带上业务单号后，
     * 即便微信因为重试产生了不同 {@code id}，同一笔业务仍然会被唯一索引挡住。</p>
     */
    static String buildDedupKey(String eventType, String businessNo, String resourceId) {
        return (eventType == null ? "UNKNOWN" : eventType)
            + ":" + (businessNo == null ? "-" : businessNo)
            + ":" + (resourceId == null ? "-" : resourceId);
    }
}
