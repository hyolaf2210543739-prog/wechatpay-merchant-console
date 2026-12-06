package io.github.wxmc.application.port;

/**
 * 口令哈希端口（企划书 11.2：Argon2id 64MB/3 轮/并行 4，或 bcrypt cost 12）。
 */
public interface PasswordHasher {

    String hash(String rawPassword);

    /**
     * 校验。实现必须做常量时间比较，且对非法格式返回 false 而不是抛异常。
     */
    boolean verify(String rawPassword, String storedHash);
}
