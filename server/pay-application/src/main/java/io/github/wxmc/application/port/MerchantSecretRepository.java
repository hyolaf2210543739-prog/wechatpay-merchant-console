package io.github.wxmc.application.port;

import io.github.wxmc.domain.security.SealedSecret;
import java.util.Optional;

/**
 * 商户级密钥仓储端口（APIv3 密钥、小程序 AppSecret）。
 *
 * <p>只存密文：端口签名里没有 {@code String plaintext} 这种返回类型，
 * 解密必须显式经过 {@link SecretCipher}——这样"代码里永不出现明文密钥"
 * 在类型层面就成立，而不是靠 code review 提醒（企划书 11.3 / 22.3）。</p>
 */
public interface MerchantSecretRepository {

    Optional<SealedSecret> findApiV3Key(long merchantId);

    Optional<SealedSecret> findAppSecret(long merchantId);

    void saveApiV3Key(long merchantId, SealedSecret sealed);

    void saveAppSecret(long merchantId, SealedSecret sealed);
}
