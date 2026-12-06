package io.github.wxmc.adapter.web.security;

import io.github.wxmc.application.port.TotpVerifier;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * TOTP（RFC 6238）实现，供管理员/财务的第二因素使用。
 *
 * <p>刻意实现一遍而不引第三方库：算法只有 30 行，且"验证码窗口"这种安全参数
 * 必须能被审计而不是埋在依赖里。窗口取 ±1 步（共 90 秒），兼顾时钟漂移与暴力破解成本。</p>
 */
public class Rfc6238TotpVerifier implements TotpVerifier {

    private static final int DIGITS = 6;
    private static final int STEP_SECONDS = 30;
    private static final int WINDOW = 1;
    private static final String HMAC_ALGORITHM = "HmacSHA1";
    private static final int SECRET_BYTES = 20;

    private final SecureRandom random = new SecureRandom();

    @Override
    public String generateSecret() {
        byte[] bytes = new byte[SECRET_BYTES];
        random.nextBytes(bytes);
        return Base32.encode(bytes);
    }

    @Override
    public String provisioningUri(String secret, String accountName, String issuer) {
        String label = urlEncode(issuer) + ":" + urlEncode(accountName);
        return "otpauth://totp/" + label + "?secret=" + secret + "&issuer=" + urlEncode(issuer)
            + "&algorithm=SHA1&digits=" + DIGITS + "&period=" + STEP_SECONDS;
    }

    @Override
    public boolean verify(String secretBase32, String code, Instant at) {
        if (secretBase32 == null || code == null || !code.matches("^[0-9]{6}$")) {
            return false;
        }
        long counter = at.getEpochSecond() / STEP_SECONDS;
        byte[] secret;
        try {
            secret = Base32.decode(secretBase32);
        } catch (IllegalArgumentException ex) {
            // 密钥格式非法：按校验失败处理，绝不把异常抛给调用方（避免变成探测面）
            return false;
        }
        for (int offset = -WINDOW; offset <= WINDOW; offset++) {
            String candidate = generate(secret, counter + offset);
            if (constantTimeEquals(candidate, code)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String currentCode(String secretBase32, Instant at) {
        return generate(Base32.decode(secretBase32), at.getEpochSecond() / STEP_SECONDS);
    }

    private String generate(byte[] secret, long counter) {
        try {
            byte[] counterBytes = ByteBuffer.allocate(8).putLong(counter).array();
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret, HMAC_ALGORITHM));
            byte[] hash = mac.doFinal(counterBytes);
            int offset = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[offset] & 0x7F) << 24)
                | ((hash[offset + 1] & 0xFF) << 16)
                | ((hash[offset + 2] & 0xFF) << 8)
                | (hash[offset + 3] & 0xFF);
            int otp = binary % 1_000_000;
            return String.format(Locale.ROOT, "%06d", otp);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("TOTP 计算失败", ex);
        }
    }

    private boolean constantTimeEquals(String expected, String actual) {
        if (expected.length() != actual.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < expected.length(); i++) {
            diff |= expected.charAt(i) ^ actual.charAt(i);
        }
        return diff == 0;
    }

    private String urlEncode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }
}
