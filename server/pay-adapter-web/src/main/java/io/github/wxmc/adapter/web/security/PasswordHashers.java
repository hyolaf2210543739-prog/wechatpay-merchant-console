package io.github.wxmc.adapter.web.security;

import io.github.wxmc.application.port.PasswordHasher;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/**
 * 口令哈希实现：新口令一律 Argon2id，历史 bcrypt 仍可校验（便于平滑迁移）。
 *
 * <p>参数取 OWASP 推荐档：m=64MiB、t=3、p=4。参数写在哈希串里，
 * 将来调参不需要数据迁移——校验时按串内参数复算即可。</p>
 */
public class PasswordHashers implements PasswordHasher {

    private static final int SALT_BYTES = 16;
    private static final int HASH_BYTES = 32;
    private static final int MEMORY_KIB = 64 * 1024;
    private static final int ITERATIONS = 3;
    private static final int PARALLELISM = 4;
    private static final String PREFIX = "$argon2id$v=19$";

    private final SecureRandom random = new SecureRandom();
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder(12);

    @Override
    public String hash(String rawPassword) {
        byte[] salt = new byte[SALT_BYTES];
        random.nextBytes(salt);
        byte[] hash = argon2(rawPassword, salt, MEMORY_KIB, ITERATIONS, PARALLELISM);
        Base64.Encoder encoder = Base64.getEncoder().withoutPadding();
        return PREFIX + "m=" + MEMORY_KIB + ",t=" + ITERATIONS + ",p=" + PARALLELISM + "$"
            + encoder.encodeToString(salt) + "$" + encoder.encodeToString(hash);
    }

    @Override
    public boolean verify(String rawPassword, String storedHash) {
        if (rawPassword == null || storedHash == null || storedHash.isBlank()) {
            return false;
        }
        if (storedHash.startsWith("$2")) {
            return bcrypt.matches(rawPassword, storedHash);
        }
        if (!storedHash.startsWith(PREFIX)) {
            return false;
        }
        try {
            String[] parts = storedHash.substring(PREFIX.length()).split("\\$");
            if (parts.length != 3) {
                return false;
            }
            int memory = MEMORY_KIB;
            int iterations = ITERATIONS;
            int parallelism = PARALLELISM;
            for (String token : parts[0].split(",")) {
                String[] kv = token.split("=");
                if (kv.length != 2) {
                    continue;
                }
                int value = Integer.parseInt(kv[1]);
                switch (kv[0].toLowerCase(Locale.ROOT)) {
                    case "m" -> memory = value;
                    case "t" -> iterations = value;
                    case "p" -> parallelism = value;
                    default -> { }
                }
            }
            Base64.Decoder decoder = Base64.getDecoder();
            byte[] salt = decoder.decode(parts[1]);
            byte[] expected = decoder.decode(parts[2]);
            byte[] actual = argon2(rawPassword, salt, memory, iterations, parallelism);
            return MessageDigest.isEqual(expected, actual);
        } catch (RuntimeException ex) {
            // 非法哈希格式一律视为校验失败，不向调用方泄露原因
            return false;
        }
    }

    private byte[] argon2(String rawPassword, byte[] salt, int memory, int iterations, int parallelism) {
        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withSalt(salt)
            .withMemoryAsKB(memory)
            .withIterations(iterations)
            .withParallelism(parallelism)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(params);
        byte[] output = new byte[HASH_BYTES];
        generator.generateBytes(rawPassword.toCharArray(), output);
        return output;
    }
}
