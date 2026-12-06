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
        return new SealedSecret(PREFIX + plaintext, "wrapped-dek", "kek-test-1", 1,
            SealedSecret.ALG_AES_256_GCM);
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
        return cipherText.substring(PREFIX.length());
    }

    @Override
    public String currentKekId() {
        return "kek-test-1";
    }

}
