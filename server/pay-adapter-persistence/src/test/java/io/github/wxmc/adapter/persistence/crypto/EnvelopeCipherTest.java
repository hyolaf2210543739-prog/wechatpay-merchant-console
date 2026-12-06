package io.github.wxmc.adapter.persistence.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.security.SealedSecret;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link EnvelopeCipher} 测试（信封加密）。
 *
 * <p>覆盖三类"出事一定会上新闻"的场景：密文被篡改、KEK 版本找不到、KEK 配置缺失。
 * 加密算法本身的正确性由 JCE 保证，这里验证的是"本工程有没有用错它"。</p>
 */
class EnvelopeCipherTest {

    @Test
    @DisplayName("往返：多字节字符、空串与长文本都能原样解密")
    void roundTripsVariousPlaintexts() {
        EnvelopeCipher cipher = TestFixtures.cipher();
        String chinese = "微信支付 APIv3 密钥（含中文与符号 %$#@）";
        String longText = "k".repeat(4096);

        for (String plaintext : new String[] {chinese, longText, "", "a"}) {
            SealedSecret sealed = cipher.seal(plaintext);
            assertThat(cipher.open(sealed)).isEqualTo(plaintext);
        }
    }

    @Test
    @DisplayName("同一明文两次加密的密文不同（随机 DEK + 随机 IV）")
    void sealingIsRandomized() {
        EnvelopeCipher cipher = TestFixtures.cipher();

        SealedSecret first = cipher.seal("same-plaintext");
        SealedSecret second = cipher.seal("same-plaintext");

        assertThat(first.cipherText()).isNotEqualTo(second.cipherText());
        assertThat(first.wrappedDek()).isNotEqualTo(second.wrappedDek());
        assertThat(cipher.open(first)).isEqualTo(cipher.open(second)).isEqualTo("same-plaintext");
    }

    @Test
    @DisplayName("篡改密文：解密失败并抛 SECRET_DECRYPT_FAILED（绝不降级为明文）")
    void tamperedCipherTextFailsToOpen() {
        EnvelopeCipher cipher = TestFixtures.cipher();
        SealedSecret sealed = cipher.seal("merchant-private-key");
        byte[] raw = Base64.getDecoder().decode(sealed.cipherText());
        raw[raw.length - 1] = (byte) (raw[raw.length - 1] ^ 0x01);
        SealedSecret tampered = new SealedSecret(Base64.getEncoder().encodeToString(raw), sealed.wrappedDek(),
            sealed.kekId(), sealed.keyVersion(), sealed.algorithm());

        assertThatThrownBy(() -> cipher.open(tampered))
            .isInstanceOf(DomainException.class)
            .satisfies(thrown -> assertThat(((DomainException) thrown).code())
                .isEqualTo(ErrorCodes.SECRET_DECRYPT_FAILED));
    }

    @Test
    @DisplayName("篡改被包裹的 DEK：解密失败")
    void tamperedWrappedDekFailsToOpen() {
        EnvelopeCipher cipher = TestFixtures.cipher();
        SealedSecret sealed = cipher.seal("apiv3-key");
        byte[] raw = Base64.getDecoder().decode(sealed.wrappedDek());
        raw[0] = (byte) (raw[0] ^ 0xFF);
        SealedSecret tampered = new SealedSecret(sealed.cipherText(), Base64.getEncoder().encodeToString(raw),
            sealed.kekId(), sealed.keyVersion(), sealed.algorithm());

        assertThatThrownBy(() -> cipher.open(tampered))
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("解密失败");
    }

    @Test
    @DisplayName("未知 KEK 标识：抛 SECRET_KEK_UNKNOWN，提示保留旧版本密钥")
    void unknownKekIdIsReported() {
        EnvelopeCipher cipher = TestFixtures.cipher();
        SealedSecret sealed = cipher.seal("app-secret");
        SealedSecret fromFuture = new SealedSecret(sealed.cipherText(), sealed.wrappedDek(), "kek-v99",
            sealed.keyVersion(), sealed.algorithm());

        assertThatThrownBy(() -> cipher.open(fromFuture))
            .isInstanceOf(DomainException.class)
            .satisfies(thrown -> assertThat(((DomainException) thrown).code())
                .isEqualTo(ErrorCodes.SECRET_KEK_UNKNOWN))
            .hasMessageContaining("WXMC_KEK_ID_");
    }

    @Test
    @DisplayName("多版本 KEK：轮换后旧密文仍可解密，新密文用新版本包裹")
    void supportsKekRotation() {
        EnvelopeCipher beforeRotation = TestFixtures.cipher();
        SealedSecret legacy = beforeRotation.seal("legacy-private-key");
        assertThat(legacy.kekId()).isEqualTo("kek-v1");
        assertThat(legacy.keyVersion()).isEqualTo(1);

        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("WXMC_KEK_BASE64", TestFixtures.KEK_V2);
        variables.put("WXMC_KEK_VERSION", "2");
        variables.put("WXMC_KEK_ID_1", TestFixtures.KEK_V1);
        EnvelopeCipher rotated = EnvelopeCipher.fromVariables(variables);

        assertThat(rotated.currentKekId()).isEqualTo("kek-v2");
        assertThat(rotated.currentKeyVersion()).isEqualTo(2);
        assertThat(rotated.open(legacy)).as("旧密文必须还能解开").isEqualTo("legacy-private-key");

        SealedSecret fresh = rotated.seal("new-private-key");
        assertThat(fresh.kekId()).isEqualTo("kek-v2");
        assertThat(rotated.open(fresh)).isEqualTo("new-private-key");
        assertThatThrownBy(() -> beforeRotation.open(fresh))
            .as("只持有旧 KEK 的实例解不开新一代密文").isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("KEK 缺失：启动期直接失败并给出可操作的中文提示")
    void missingKekFailsFastWithActionableMessage() {
        assertThatThrownBy(() -> EnvelopeCipher.fromVariables(Map.of()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("WXMC_KEK_BASE64")
            .hasMessageContaining("openssl rand -base64 32");
        assertThatThrownBy(() -> EnvelopeCipher.fromVariables(null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("WXMC_KEK_BASE64");
    }

    @Test
    @DisplayName("KEK 格式非法：Base64 非法或长度不是 32 字节都拒绝启动")
    void invalidKekMaterialIsRejected() {
        assertThatThrownBy(() -> EnvelopeCipher.fromVariables(Map.of("WXMC_KEK_BASE64", "not-base64!!")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Base64");
        assertThatThrownBy(() -> EnvelopeCipher.fromVariables(Map.of("WXMC_KEK_BASE64",
            Base64.getEncoder().encodeToString(new byte[16]))))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("32 字节");
    }

    @Test
    @DisplayName("密文对象 toString 不泄漏密文内容（防止日志把它打出来）")
    void sealedSecretToStringDoesNotLeak() {
        SealedSecret sealed = TestFixtures.cipher().seal("top-secret-value");

        assertThat(sealed.toString())
            .doesNotContain("top-secret-value")
            .doesNotContain(sealed.cipherText())
            .contains("kek=");
    }

    @Test
    @DisplayName("截断密文：长度不足 IV 时明确报错而不是抛底层异常")
    void truncatedCipherTextIsRejected() {
        EnvelopeCipher cipher = TestFixtures.cipher();
        SealedSecret sealed = cipher.seal("value");
        SealedSecret truncated = new SealedSecret(Base64.getEncoder().encodeToString(new byte[] {1, 2, 3}),
            sealed.wrappedDek(), sealed.kekId(), sealed.keyVersion(), sealed.algorithm());

        assertThatThrownBy(() -> cipher.open(truncated))
            .isInstanceOf(DomainException.class)
            .satisfies(thrown -> assertThat(((DomainException) thrown).code())
                .isEqualTo(ErrorCodes.SECRET_DECRYPT_FAILED));
    }
}
