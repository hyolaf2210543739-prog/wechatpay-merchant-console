package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.SecretCipher;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.security.SealedSecret;

/**
 * 信封加密的替身：密文可逆，但明文绝不等于密文（用于断言"私钥没有明文落库"）。
 */
public final class FakeSecretCipher implements SecretCipher {

    private static final String PREFIX = "sealed::";
    public boolean failOnOpen;
    public int openCalls;

    @Override
    public SealedSecret seal(String plaintext) {
        if (plaintext == null) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "明文不能为空");
        }
        // 用 Base64 扮一次"密文"：可逆但绝不含明文，这样才能断言"库里没有明文"
        String cipherText = PREFIX + java.util.Base64.getEncoder()
            .encodeToString(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return new SealedSecret(cipherText, "wrapped-dek", "kek-test-1", 1, SealedSecret.ALG_AES_256_GCM);
    }

    @Override
    public String open(SealedSecret secret) {
        openCalls++;
        if (failOnOpen) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "KEK 不可用");
        }
        String cipherText = secret.cipherText();
        if (!cipherText.startsWith(PREFIX)) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "密文格式不正确");
        }
        try {
            return new String(java.util.Base64.getDecoder().decode(cipherText.substring(PREFIX.length())),
                java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "密文格式不正确");
        }
    }

    @Override
    public String currentKekId() {
        return "kek-test-1";
    }

}
