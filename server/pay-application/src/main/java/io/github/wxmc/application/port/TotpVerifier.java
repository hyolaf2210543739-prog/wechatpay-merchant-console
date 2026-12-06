package io.github.wxmc.application.port;

import java.time.Instant;

/**
 * TOTP（RFC 6238）端口：管理员与财务强制 MFA。
 */
public interface TotpVerifier {

    /** 生成 Base32 密钥（160 bit）。 */
    String generateSecret();

    /** 生成 otpauth:// URI，供前端渲染二维码。 */
    String provisioningUri(String secret, String accountName, String issuer);

    /**
     * 校验 6 位动态码，允许 ±1 个时间窗口。
     */
    boolean verify(String secretBase32, String code, Instant at);

    /** 当前动态码（仅测试与绑定确认使用）。 */
    String currentCode(String secretBase32, Instant at);
}
