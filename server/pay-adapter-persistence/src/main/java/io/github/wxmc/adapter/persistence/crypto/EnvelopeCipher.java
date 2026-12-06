package io.github.wxmc.adapter.persistence.crypto;

import io.github.wxmc.application.port.SecretCipher;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.security.SealedSecret;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM 信封加密实现（企划书 11.3）。
 *
 * <p><b>为什么不直接拿 KEK 加密业务数据</b>：KEK 只应该出现在极少数位置（环境变量 /
 * KMS），而业务数据要加解密的次数远多于轮换次数。信封加密把两者解耦成两层：
 * 每条数据一把随机 DEK（用完即弃，泄漏一条不影响其它条），DEK 再用 KEK 包裹后与数据
 * 一起存储。于是"轮换 KEK"只需重新包裹 DEK，不用重写密文正文；
 * 而"只泄漏了某一条密文"也不足以解出其它数据。</p>
 *
 * <p><b>为什么 GCM 的 IV 与密文拼在一起存</b>：GCM 的 IV 一旦重复使用，密钥流就会重复，
 * 明文相等关系直接暴露（对同一商户的 openid 这类低熵数据几乎是灾难）。
 * 本实现每次加密都用 {@link SecureRandom} 生成 12 字节 IV 并前置拼接，
 * 调用方没有任何机会"复用上次的 IV"。</p>
 *
 * <p><b>失败即停</b>：KEK 缺失时构造直接抛异常，让应用启动失败。原因是
 * "带着不可用的密钥体系跑起来"比"起不来"危险得多——前者会把密文写入库里、
 * 把无法解密的密文当成正常数据传播，事后只能靠改库修数据。</p>
 */
public final class EnvelopeCipher implements SecretCipher {

    /** 当前 KEK 的环境变量名。 */
    public static final String ENV_KEK = "WXMC_KEK_BASE64";
    /** 当前 KEK 的版本号（默认 1），决定 {@code SealedSecret.kekId}。 */
    public static final String ENV_KEK_VERSION = "WXMC_KEK_VERSION";
    /** 历史/轮换期 KEK 的环境变量前缀：{@code WXMC_KEK_ID_<版本号>}。 */
    public static final String ENV_KEK_ID_PREFIX = "WXMC_KEK_ID_";

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String ALGORITHM = "AES";
    private static final int KEK_BYTES = 32;
    private static final int DEK_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final int currentVersion;
    private final String currentKekId;
    private final Map<String, SecretKey> keks;

    private EnvelopeCipher(int currentVersion, Map<String, SecretKey> keks) {
        this.currentVersion = currentVersion;
        this.currentKekId = kekIdOf(currentVersion);
        this.keks = Map.copyOf(keks);
        if (!this.keks.containsKey(currentKekId)) {
            throw new IllegalStateException("当前 KEK（" + currentKekId + "）不可用，无法启用信封加密");
        }
    }

    /**
     * 从环境变量表构造。
     *
     * @param variables 形如 {@code {"WXMC_KEK_BASE64": "...", "WXMC_KEK_ID_1": "..."}}，
     *                  由 Spring 配置类从 {@code Environment} 收集后传入（本类不依赖 Spring，便于单测）
     * @throws IllegalStateException KEK 缺失或长度不对——启动期直接失败，绝不降级
     */
    public static EnvelopeCipher fromVariables(Map<String, String> variables) {
        Map<String, String> vars = variables == null ? Map.of() : variables;
        int currentVersion = parseVersion(vars.get(ENV_KEK_VERSION));
        Map<String, SecretKey> keks = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : vars.entrySet()) {
            String name = entry.getKey();
            if (name.startsWith(ENV_KEK_ID_PREFIX)) {
                int version = parseVersion(name.substring(ENV_KEK_ID_PREFIX.length()));
                keks.put(kekIdOf(version), decodeKey(entry.getValue(), name));
            }
        }
        String currentMaterial = vars.get(ENV_KEK);
        if (currentMaterial == null || currentMaterial.isBlank()) {
            throw new IllegalStateException(missingKekMessage());
        }
        keks.put(kekIdOf(currentVersion), decodeKey(currentMaterial, ENV_KEK));
        return new EnvelopeCipher(currentVersion, keks);
    }

    /** 便于测试与"仅用历史 KEK 解密"的场景构造多版本密钥环。 */
    public static EnvelopeCipher of(int currentVersion, Map<Integer, byte[]> kekMaterials) {
        Map<String, SecretKey> keks = new LinkedHashMap<>();
        kekMaterials.forEach((version, material) -> keks.put(kekIdOf(version), toKey(material, "kek-v" + version)));
        return new EnvelopeCipher(currentVersion, keks);
    }

    @Override
    public SealedSecret seal(String plaintext) {
        Objects.requireNonNull(plaintext, "plaintext");
        SecretKey kek = keks.get(currentKekId);
        byte[] dekBytes = randomBytes(DEK_BYTES);
        try {
            SecretKey dek = new SecretKeySpec(dekBytes, ALGORITHM);
            byte[] cipherText = encrypt(dek, plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] wrappedDek = encrypt(kek, dekBytes);
            return new SealedSecret(base64(cipherText), base64(wrappedDek), currentKekId, currentVersion,
                SealedSecret.ALG_AES_256_GCM);
        } finally {
            // 明文/DEK 只在内存短暂存在：无论成功与否都清零，降低被 heap dump 捞走的概率
            Arrays.fill(dekBytes, (byte) 0);
        }
    }

    @Override
    public String open(SealedSecret secret) {
        Objects.requireNonNull(secret, "secret");
        if (!SealedSecret.ALG_AES_256_GCM.equals(secret.algorithm())) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "不支持的加密算法: " + secret.algorithm());
        }
        SecretKey kek = keks.get(secret.kekId());
        if (kek == null) {
            throw new DomainException(ErrorCodes.SECRET_KEK_UNKNOWN,
                "未知的 KEK 标识 " + secret.kekId() + "：轮换 KEK 后必须把旧 KEK 保留为 WXMC_KEK_ID_<旧版本号>");
        }
        byte[] dekBytes = null;
        byte[] plain = null;
        try {
            dekBytes = decrypt(kek, unbase64(secret.wrappedDek()));
            plain = decrypt(new SecretKeySpec(dekBytes, ALGORITHM), unbase64(secret.cipherText()));
            return new String(plain, StandardCharsets.UTF_8);
        } finally {
            if (dekBytes != null) {
                Arrays.fill(dekBytes, (byte) 0);
            }
            if (plain != null) {
                Arrays.fill(plain, (byte) 0);
            }
        }
    }

    @Override
    public String currentKekId() {
        return currentKekId;
    }

    /** 当前密钥版本（轮换时写入审计，便于回答"这条密文是哪一代 KEK 包的"）。 */
    public int currentKeyVersion() {
        return currentVersion;
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private static byte[] encrypt(SecretKey key, byte[] plain) {
        byte[] iv = randomBytes(IV_BYTES);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] sealed = cipher.doFinal(plain);
            byte[] out = new byte[IV_BYTES + sealed.length];
            System.arraycopy(iv, 0, out, 0, IV_BYTES);
            System.arraycopy(sealed, 0, out, IV_BYTES, sealed.length);
            return out;
        } catch (GeneralSecurityException ex) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "加密失败（当前运行环境不支持 AES-GCM）", ex);
        }
    }

    private static byte[] decrypt(SecretKey key, byte[] payload) {
        if (payload.length <= IV_BYTES) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "密文长度不合法");
        }
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, payload, 0, IV_BYTES));
            return cipher.doFinal(payload, IV_BYTES, payload.length - IV_BYTES);
        } catch (GeneralSecurityException ex) {
            // 篡改、密钥不匹配、截断都收敛到同一个对外错误码，避免成为解密预言机
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "密文解密失败（密钥版本不匹配或密文被篡改）");
        }
    }

    private static SecretKey toKey(byte[] material, String label) {
        if (material == null || material.length != KEK_BYTES) {
            throw new IllegalStateException("KEK（" + label + "）必须是 " + KEK_BYTES + " 字节的 AES-256 密钥材料");
        }
        return new SecretKeySpec(material, ALGORITHM);
    }

    private static SecretKey decodeKey(String material, String label) {
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(material.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("KEK（" + label + "）不是合法的 Base64 文本；"
                + "请用 openssl rand -base64 32 生成");
        }
        return toKey(decoded, label);
    }

    private static String kekIdOf(int version) {
        return "kek-v" + version;
    }

    private static int parseVersion(String raw) {
        if (raw == null || raw.isBlank()) {
            return 1;
        }
        try {
            int version = Integer.parseInt(raw.trim());
            if (version < 1) {
                throw new IllegalStateException("KEK 版本号必须 ≥ 1");
            }
            return version;
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("KEK 版本号不是合法整数: " + raw);
        }
    }

    private static String missingKekMessage() {
        return """
            缺少环境变量 WXMC_KEK_BASE64，拒绝启动：信封加密的主密钥（KEK）只允许来自环境变量或 KMS，\
            代码与配置文件中不得出现明文密钥（企划书 11.3）。

            生成并注入一把 32 字节 KEK：
              export WXMC_KEK_BASE64="$(openssl rand -base64 32)"

            轮换时请保留旧密钥：把旧 KEK 命名为 WXMC_KEK_ID_<旧版本号>，
            并把 WXMC_KEK_VERSION 指向新版本号；否则历史密文（商户私钥、APIv3 密钥、
            payer openid、回调报文）将永久无法解密。""";
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static String base64(byte[] raw) {
        return Base64.getEncoder().encodeToString(raw);
    }

    private static byte[] unbase64(String text) {
        try {
            return Base64.getDecoder().decode(text);
        } catch (IllegalArgumentException ex) {
            throw new DomainException(ErrorCodes.SECRET_DECRYPT_FAILED, "密文不是合法的 Base64 文本");
        }
    }
}
