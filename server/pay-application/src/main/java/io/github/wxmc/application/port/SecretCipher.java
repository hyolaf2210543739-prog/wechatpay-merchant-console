package io.github.wxmc.application.port;

import io.github.wxmc.domain.security.SealedSecret;

/**
 * 信封加密端口（企划书 11.3）。
 *
 * <p>明文只在内存短暂存在，用后清零；解密必须写审计并独立限流。
 * 实现位于 adapter 层，KEK 来自环境变量 / KMS，代码里永不出现明文密钥。</p>
 */
public interface SecretCipher {

    /**
     * 加密明文（APIv3 密钥、商户私钥、AppSecret 等）。
     */
    SealedSecret seal(String plaintext);

    /**
     * 解密。失败抛 {@code SECRET_DECRYPT_FAILED}，绝不降级为明文返回。
     */
    String open(SealedSecret secret);

    /** 当前 KEK 标识，用于写入审计与轮换。 */
    String currentKekId();
}
