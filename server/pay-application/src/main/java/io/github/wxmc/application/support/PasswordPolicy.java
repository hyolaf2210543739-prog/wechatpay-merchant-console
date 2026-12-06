package io.github.wxmc.application.support;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.util.Set;

/**
 * 口令策略（企划书 11.2）。
 *
 * <p>刻意<b>不做 90 天强制轮换</b>：NIST SP 800-63B 明确指出强制轮换会促使用户使用弱口令模式。
 * 这里约束的是长度、字典与相似度。</p>
 */
public final class PasswordPolicy {

    /** 最小长度 12。 */
    public static final int MIN_LENGTH = 12;
    /** 上限防止 Argon2 长口令 DoS。 */
    public static final int MAX_LENGTH = 128;

    /** 常见弱口令（生产可替换为完整字典，此处内置高频项）。 */
    private static final Set<String> WEAK_PASSWORDS = Set.of(
        "password1234", "123456789012", "qwertyuiop12", "admin1234567",
        "password123!", "wechatpay123", "wxmc123456789", "abcd12345678");

    private PasswordPolicy() {
    }

    public static void validate(String rawPassword, String username) {
        if (rawPassword == null || rawPassword.length() < MIN_LENGTH) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "口令长度至少 " + MIN_LENGTH + " 位");
        }
        if (rawPassword.length() > MAX_LENGTH) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "口令长度不得超过 " + MAX_LENGTH + " 位");
        }
        String lower = rawPassword.toLowerCase(java.util.Locale.ROOT);
        if (username != null && lower.contains(username.toLowerCase(java.util.Locale.ROOT))) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "口令不得包含用户名");
        }
        if (WEAK_PASSWORDS.contains(lower)) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "口令过于常见，请更换");
        }
        if (isSingleRepeatedChar(lower) || isSequential(lower)) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "口令不得为重复字符或连续序列");
        }
        if (characterClasses(rawPassword) < 3) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "口令需包含大写、小写、数字、符号中的至少三类");
        }
    }

    private static boolean isSingleRepeatedChar(String value) {
        char first = value.charAt(0);
        for (int i = 1; i < value.length(); i++) {
            if (value.charAt(i) != first) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSequential(String value) {
        boolean ascending = true;
        boolean descending = true;
        for (int i = 1; i < value.length(); i++) {
            if (value.charAt(i) - value.charAt(i - 1) != 1) {
                ascending = false;
            }
            if (value.charAt(i - 1) - value.charAt(i) != 1) {
                descending = false;
            }
        }
        return ascending || descending;
    }

    private static int characterClasses(String value) {
        boolean upper = false;
        boolean lower = false;
        boolean digit = false;
        boolean symbol = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isUpperCase(c)) {
                upper = true;
            } else if (Character.isLowerCase(c)) {
                lower = true;
            } else if (Character.isDigit(c)) {
                digit = true;
            } else {
                symbol = true;
            }
        }
        return (upper ? 1 : 0) + (lower ? 1 : 0) + (digit ? 1 : 0) + (symbol ? 1 : 0);
    }
}
