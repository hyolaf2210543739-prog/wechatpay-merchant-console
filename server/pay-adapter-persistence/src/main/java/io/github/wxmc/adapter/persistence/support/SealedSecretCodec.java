package io.github.wxmc.adapter.persistence.support;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.security.SealedSecret;
import java.nio.charset.StandardCharsets;

/**
 * {@link SealedSecret} 与 {@code VARBINARY} 列之间的编解码。
 *
 * <p><b>为什么把密文压成一段自描述字符串再存 VARBINARY</b>：信封加密产物有五个
 * 必需部件（密文、被包裹的 DEK、KEK 标识、密钥版本、算法），少任何一个都解不开。
 * 如果拆成五列，任何一次 ALTER、任何一次部分更新都可能让它们错位；
 * 存成一个自描述的整体（带格式版本前缀）后，"密文与其元数据不可分离"就成了结构性质，
 * 而不是靠代码自觉。加了 {@code v1|} 前缀，将来换算法可以并行读新旧两种格式。</p>
 *
 * <p>字段以 {@code |} 分隔：Base64 字母表里没有 {@code |}，KEK 标识由本工程控制
 * （同样不含 {@code |}），因此不需要转义，也不会有"分隔符出现在数据里"的解析歧义。</p>
 */
public final class SealedSecretCodec {

    private static final String FORMAT_V1 = "v1";
    private static final char SEPARATOR = '|';
    private static final int FIELD_COUNT = 6;

    private SealedSecretCodec() {
    }

    /** 编码为可直接写入 {@code VARBINARY} 列的字节。 */
    public static byte[] encode(SealedSecret secret) {
        if (secret == null) {
            // 调用方负责"无值时写 NULL"；这里拒绝 null 是为了避免"返回 null 数组"这种
            // 既容易被解引用、又会让 SpotBugs 报 PZLA 的写法。
            throw new IllegalArgumentException("secret 不能为空");
        }
        String joined = FORMAT_V1 + SEPARATOR
            + secret.kekId() + SEPARATOR
            + secret.keyVersion() + SEPARATOR
            + secret.algorithm() + SEPARATOR
            + secret.cipherText() + SEPARATOR
            + secret.wrappedDek();
        return joined.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 从列值解码。
     *
     * @return {@code null} 表示该列为空（未设置密文字段）
     * @throws DomainException 密文被截断或格式不可识别（{@code SECRET_DECRYPT_FAILED}）
     */
    public static SealedSecret decode(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return null;
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        String[] parts = text.split("\\|", FIELD_COUNT);
        if (parts.length != FIELD_COUNT || !FORMAT_V1.equals(parts[0])) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "密文字段格式不可识别");
        }
        int keyVersion;
        try {
            keyVersion = Integer.parseInt(parts[2]);
        } catch (NumberFormatException ex) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "密文字段中的密钥版本不合法");
        }
        return new SealedSecret(parts[4], parts[5], parts[1], keyVersion, parts[3]);
    }
}
