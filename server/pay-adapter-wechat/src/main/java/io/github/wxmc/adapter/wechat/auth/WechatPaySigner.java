package io.github.wxmc.adapter.wechat.auth;

import com.wechat.pay.java.core.util.NonceUtil;
import com.wechat.pay.java.core.util.PemUtil;
import io.github.wxmc.domain.channel.ChannelException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * APIv3 签名与验签（{@code SHA256withRSA}）。
 *
 * <p><b>待签名串必须严格按官方规则，一个字符都不能错</b>：</p>
 * <pre>
 *   请求签名：  HTTP方法\nURL(含query)\n时间戳\n随机串\n请求体\n
 *   回调验签：  时间戳\n随机串\n报文主体\n
 * </pre>
 *
 * <p>为什么自己实现而不用 SDK 的 {@code WechatPay2Credential}/{@code NotificationParser}：
 * 本项目需要"按商户分别取私钥、按 {@code Wechatpay-Serial} 选平台证书、未命中时强制刷新"，
 * 而这些能力在 SDK 里是绑定在 {@code Config} 上的单例行为，无法做到多商户共用一个进程。
 * SDK 仍被使用在：PEM 解析（{@code PemUtil}）、随机串（{@code NonceUtil}）、
 * AEAD 解密（见 {@code WechatNotifyVerifier}），以及测试里作为"官方实现"做交叉校验——
 * {@code WechatPaySignerTest} 会用 SDK 生成的 Authorization 头反推本类的待签名串，
 * 从而证明拼串与官方实现逐字节一致。</p>
 *
 * <p><b>注意 URL 口径</b>：待签名串里的 URL 只含 path+query，不含 scheme/host；
 * 传完整 URL 会被直接拒绝，避免"看起来能跑、线上全部 401"。</p>
 *
 * <p>线程安全：本类只持有不可变字段与无状态的 {@link Signature} 实例（每次新建），可共享。</p>
 */
public final class WechatPaySigner {

    private static final Logger LOG = LoggerFactory.getLogger(WechatPaySigner.class);

    private static final String SIGN_ALGORITHM = "SHA256withRSA";
    private static final int NONCE_LENGTH = 32;

    private final String merchantId;
    private final String serialNo;
    private final PrivateKey privateKey;
    private final Supplier<String> nonceSupplier;
    private final Clock clock;

    /**
     * @param merchantId 商户号（服务商模式下是服务商 mchid，请求由他签名）
     * @param serialNo   商户 API 证书序列号（写入 {@code serial_no}）
     * @param privateKey 商户 API 私钥
     */
    public WechatPaySigner(String merchantId, String serialNo, PrivateKey privateKey) {
        this(merchantId, serialNo, privateKey, () -> NonceUtil.createNonce(NONCE_LENGTH), Clock.systemUTC());
    }

    /**
     * 可注入随机串与时钟的构造器：仅用于让签名结果可复现（测试与问题复现）。
     */
    public WechatPaySigner(String merchantId, String serialNo, PrivateKey privateKey,
                           Supplier<String> nonceSupplier, Clock clock) {
        this.merchantId = requireText(merchantId, "merchantId");
        this.serialNo = requireText(serialNo, "serialNo");
        this.privateKey = Objects.requireNonNull(privateKey, "privateKey");
        this.nonceSupplier = Objects.requireNonNull(nonceSupplier, "nonceSupplier");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 从 PKCS#8 PEM 文本构造（PEM 解析交给 SDK 的 {@code PemUtil}，避免自己实现 base64/头尾解析）。
     */
    public static WechatPaySigner fromPrivateKeyPem(String merchantId, String serialNo, String privateKeyPem) {
        if (privateKeyPem == null || privateKeyPem.isBlank()) {
            throw new ChannelException("商户私钥为空", "CREDENTIAL_INVALID", false);
        }
        PrivateKey key;
        try {
            key = PemUtil.loadPrivateKeyFromString(privateKeyPem);
        } catch (RuntimeException ex) {
            // 不打印 PEM 内容，只说明解析失败：日志里出现私钥是最严重的泄露。
            LOG.error("商户 API 私钥解析失败 merchantId={}", merchantId);
            throw new ChannelException("商户 API 私钥解析失败", "CREDENTIAL_INVALID", false, ex);
        }
        return new WechatPaySigner(merchantId, serialNo, key);
    }

    /**
     * 构造请求待签名串。
     *
     * @param method   HTTP 方法（大写）
     * @param url      path + query，例如 {@code /v3/pay/transactions/jsapi} 或 {@code /v3/bill/tradebill?bill_date=2026-12-05}
     * @param timestampSeconds 秒级时间戳
     * @param nonce    随机串
     * @param body     请求体（GET 传空串）
     */
    public static String buildRequestMessage(String method, String url, long timestampSeconds, String nonce, String body) {
        requireText(method, "method");
        String safeUrl = requireSignableUrl(url);
        requireText(nonce, "nonce");
        return method.toUpperCase(java.util.Locale.ROOT) + "\n" + safeUrl + "\n" + timestampSeconds + "\n"
            + nonce + "\n" + (body == null ? "" : body) + "\n";
    }

    /** 构造回调/应答待签名串：{@code 时间戳\n随机串\n报文主体\n}。 */
    public static String buildNotifyMessage(String timestamp, String nonce, String body) {
        requireText(timestamp, "timestamp");
        requireText(nonce, "nonce");
        return timestamp + "\n" + nonce + "\n" + (body == null ? "" : body) + "\n";
    }

    /** 对给定待签名串签名，返回 Base64（标准字母表，无换行）。 */
    public String sign(String message) {
        Objects.requireNonNull(message, "message");
        try {
            Signature signature = Signature.getInstance(SIGN_ALGORITHM);
            signature.initSign(privateKey);
            signature.update(message.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (GeneralSecurityException ex) {
            throw new ChannelException("签名失败", "SIGN_FAILED", false, ex);
        }
    }

    /**
     * 生成请求的 {@code Authorization} 头（内部取当前时间与随机串）。
     */
    public String authorizationHeader(String method, String url, String body) {
        Instant now = clock.instant();
        return authorizationHeader(method, url, body, now.getEpochSecond(), nonceSupplier.get());
    }

    /**
     * 生成请求的 {@code Authorization} 头（显式时间戳/随机串，便于复现问题）。
     *
     * <p>格式：{@code WECHATPAY2-SHA256-RSA2048 mchid="..",nonce_str="..",signature="..",timestamp="..",serial_no=".."}</p>
     */
    public String authorizationHeader(String method, String url, String body, long timestampSeconds, String nonce) {
        String message = buildRequestMessage(method, url, timestampSeconds, nonce, body);
        String signature = sign(message);
        // 字段顺序与官方 SDK 保持一致：mchid,nonce_str,timestamp,serial_no,signature。
        // 微信侧是按名解析的，但"和官方实现长得一样"能省掉一类没有意义的排查。
        return WechatPayHeaders.SCHEMA + " "
            + "mchid=\"" + merchantId + "\","
            + "nonce_str=\"" + nonce + "\","
            + "timestamp=\"" + timestampSeconds + "\","
            + "serial_no=\"" + serialNo + "\","
            + "signature=\"" + signature + "\"";
    }

    /**
     * 验签。签名不合法（含 base64 错误、签名不匹配）统一返回 {@code false}，
     * 由调用方决定抛哪个类型化异常——本方法不打印报文，避免把回调明文写进日志。
     */
    public static boolean verify(String message, String signatureBase64, PublicKey publicKey) {
        if (message == null || signatureBase64 == null || publicKey == null) {
            return false;
        }
        try {
            Signature signature = Signature.getInstance(SIGN_ALGORITHM);
            signature.initVerify(publicKey);
            signature.update(message.getBytes(StandardCharsets.UTF_8));
            return signature.verify(Base64.getDecoder().decode(signatureBase64));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            LOG.debug("验签失败 cause={}", ex.toString());
            return false;
        }
    }

    public String merchantId() {
        return merchantId;
    }

    public String serialNo() {
        return serialNo;
    }

    private static String requireSignableUrl(String url) {
        String value = requireText(url, "url");
        if (value.contains("://")) {
            throw new IllegalArgumentException("待签名 URL 只能是 path+query，不能含 scheme/host: " + value);
        }
        if (!value.startsWith("/")) {
            throw new IllegalArgumentException("待签名 URL 必须以 / 开头: " + value);
        }
        return value;
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        return value;
    }

    /** 不打印私钥；只暴露定位问题所需的串联信息。 */
    @Override
    public String toString() {
        return "WechatPaySigner[mchid=" + merchantId + ", serial=" + serialNo + "]";
    }
}
