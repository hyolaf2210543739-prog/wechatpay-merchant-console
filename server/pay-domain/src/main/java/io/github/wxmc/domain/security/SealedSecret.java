package io.github.wxmc.domain.security;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.util.Objects;

/**
 * 信封加密后的密文对象（企划书 11.3）。
 *
 * <p>领域层只认识"一段密文 + 用哪把 KEK 包的 + 算法标识"，
 * 不接触任何明文密钥；加解密实现放在 adapter 层（{@code EnvelopeCipher}）。
 * 这样"代码里永不出现明文密钥"可以被静态检查约束住——领域层根本没有那种类型。</p>
 *
 * @param cipherText   明文经 DEK 加密后的密文（Base64）
 * @param wrappedDek   DEK 经 KEK 加密后的密文（Base64）
 * @param kekId       KEK 标识（支持多版本并存，便于轮换）
 * @param keyVersion  密钥版本号
 * @param algorithm   算法标识，如 {@code AES-256-GCM}
 */
public record SealedSecret(
    String cipherText,
    String wrappedDek,
    String kekId,
    int keyVersion,
    String algorithm
) {

    public static final String ALG_AES_256_GCM = "AES-256-GCM";

    public SealedSecret {
        if (cipherText == null || cipherText.isBlank()) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "密文不能为空");
        }
        if (wrappedDek == null || wrappedDek.isBlank()) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "被包裹的 DEK 不能为空");
        }
        Objects.requireNonNull(kekId, "kekId");
        if (keyVersion < 1) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "密钥版本必须 ≥ 1");
        }
        Objects.requireNonNull(algorithm, "algorithm");
        if (!ALG_AES_256_GCM.equals(algorithm)) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "不支持的加密算法: " + algorithm);
        }
    }

    /** 防止密文被日志意外打印（toString 默认会带出内容）。 */
    @Override
    public String toString() {
        return "SealedSecret[kek=" + kekId + ", v=" + keyVersion + ", len=" + cipherText.length() + "]";
    }
}
