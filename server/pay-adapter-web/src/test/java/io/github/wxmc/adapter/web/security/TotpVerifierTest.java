package io.github.wxmc.adapter.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TotpVerifierTest {

    private final Rfc6238TotpVerifier totp = new Rfc6238TotpVerifier();

    /** RFC 6238 附录 B 的种子："12345678901234567890" 的 Base32 形式。 */
    private static final String RFC_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    @Test
    @DisplayName("RFC 6238 测试向量：T=59s 的 8 位口令末 6 位为 287082")
    void rfc6238Vector() {
        // T=59 → 官方 8 位结果 94287082 → 取后 6 位
        assertThat(totp.currentCode(RFC_SECRET, Instant.ofEpochSecond(59))).isEqualTo("287082");
    }

    @Test
    @DisplayName("时间窗口 ±1 步容忍时钟漂移，超出窗口拒绝")
    void windowTolerance() {
        long now = 1_700_000_000L;
        String code = totp.currentCode(RFC_SECRET, Instant.ofEpochSecond(now));
        assertThat(totp.verify(RFC_SECRET, code, Instant.ofEpochSecond(now))).isTrue();
        assertThat(totp.verify(RFC_SECRET, code, Instant.ofEpochSecond(now + 30))).isTrue();
        assertThat(totp.verify(RFC_SECRET, code, Instant.ofEpochSecond(now + 90))).isFalse();
        assertThat(totp.verify(RFC_SECRET, code, Instant.ofEpochSecond(now - 60))).isFalse();
    }

    @Test
    @DisplayName("非法输入一律返回 false，不抛异常（避免把校验逻辑变成探测面）")
    void invalidInputs() {
        Instant at = Instant.ofEpochSecond(1_700_000_000L);
        assertThat(totp.verify(RFC_SECRET, null, at)).isFalse();
        assertThat(totp.verify(null, "123456", at)).isFalse();
        assertThat(totp.verify(RFC_SECRET, "12345", at)).isFalse();
        assertThat(totp.verify(RFC_SECRET, "abcdef", at)).isFalse();
        assertThat(totp.verify("!!!not-base32!!!", "123456", at)).isFalse();
    }

    @Test
    @DisplayName("生成的密钥是 160bit Base32，且每次不同")
    void secretGeneration() {
        String first = totp.generateSecret();
        String second = totp.generateSecret();
        assertThat(first).hasSize(32).matches("[A-Z2-7]+");
        assertThat(first).isNotEqualTo(second);
    }

    @Test
    @DisplayName("otpauth URI 含必要参数，便于验证器 App 扫码")
    void provisioningUri() {
        String uri = totp.provisioningUri("JBSWY3DPEHPK3PXP", "alice@example.com", "WXMC 支付管理后台");
        assertThat(uri).startsWith("otpauth://totp/")
            .contains("secret=JBSWY3DPEHPK3PXP")
            .contains("algorithm=SHA1")
            .contains("digits=6")
            .contains("period=30");
    }
}
