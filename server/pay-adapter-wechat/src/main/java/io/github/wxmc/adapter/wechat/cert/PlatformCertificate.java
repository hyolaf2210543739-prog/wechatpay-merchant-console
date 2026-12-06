package io.github.wxmc.adapter.wechat.cert;

import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;

/**
 * 一张微信支付平台证书（公钥明文，仅用于验签，企划书 11.3 L3）。
 *
 * <p>平台证书没有保密需求，但有<b>新鲜度</b>需求：微信会滚动更新，旧证书会在某个时刻失效。
 * 因此在缓存里同时保留新旧两张（"新旧并存验签"），只按 {@code Wechatpay-Serial} 精确匹配，
 * 不用"时间最近"之类启发式规则去猜——猜错就会把合法回调判成伪造。</p>
 *
 * @param serialNo    平台证书序列号（微信下发的十六进制串，大小写不敏感）
 * @param certificate X509 证书
 */
public record PlatformCertificate(String serialNo, X509Certificate certificate) {

    public PlatformCertificate {
        if (serialNo == null || serialNo.isBlank()) {
            throw new IllegalArgumentException("平台证书序列号不能为空");
        }
        Objects.requireNonNull(certificate, "certificate");
    }

    public PublicKey publicKey() {
        return certificate.getPublicKey();
    }

    public Instant notBefore() {
        return certificate.getNotBefore().toInstant();
    }

    public Instant notAfter() {
        return certificate.getNotAfter().toInstant();
    }

    public boolean isExpired(Instant now) {
        return !now.isBefore(notAfter());
    }

    /** 是否在给定窗口内到期（用于告警钩子，默认窗口 7 天）。 */
    public boolean isExpiringWithin(Instant now, Duration window) {
        return !notAfter().isAfter(now.plus(window));
    }

    /** 与请求头 {@code Wechatpay-Serial} 是否匹配（大小写与高位补零都不敏感）。 */
    public boolean matchesSerial(String candidate) {
        return normalizeSerial(serialNo).equals(normalizeSerial(candidate));
    }

    /** 证书自身序列号的十六进制形态，用于和微信下发的 {@code serial_no} 做一致性校验。 */
    public String certificateSerialHex() {
        return certificate.getSerialNumber().toString(16);
    }

    /**
     * 序列号归一化：去空格、去前导 0、统一大写。
     *
     * <p>微信下发的是 {@code BigInteger.toString(16)} 派生的串，理论上不会有前导 0，
     * 但不同来源（证书 vs 报文）出现过大小写与补零差异，归一化比"逐字节相等"更安全。</p>
     */
    public static String normalizeSerial(String serial) {
        if (serial == null) {
            return "";
        }
        String trimmed = serial.replace(" ", "").replace(":", "").toUpperCase(Locale.ROOT);
        int index = 0;
        while (index < trimmed.length() - 1 && trimmed.charAt(index) == '0') {
            index++;
        }
        return trimmed.substring(index);
    }

    @Override
    public String toString() {
        return "PlatformCertificate[serial=" + serialNo + ", notAfter=" + notAfter() + "]";
    }
}
