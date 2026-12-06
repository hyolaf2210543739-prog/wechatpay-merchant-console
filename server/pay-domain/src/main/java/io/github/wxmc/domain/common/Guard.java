package io.github.wxmc.domain.common;

import java.util.Collection;

/**
 * 领域层的前置条件断言。统一抛 {@link DomainException}，避免到处写 if + throw。
 */
public final class Guard {

    private Guard() {
    }

    public static void require(boolean condition, String code, String message) {
        if (!condition) {
            throw new DomainException(code, message);
        }
    }

    public static <T> T notNull(T value, String code, String message) {
        if (value == null) {
            throw new DomainException(code, message);
        }
        return value;
    }

    public static String notBlank(String value, String code, String message) {
        if (value == null || value.isBlank()) {
            throw new DomainException(code, message);
        }
        return value;
    }

    public static <T> Collection<T> notEmpty(Collection<T> value, String code, String message) {
        if (value == null || value.isEmpty()) {
            throw new DomainException(code, message);
        }
        return value;
    }

    public static long positive(long value, String code, String message) {
        if (value <= 0) {
            throw new DomainException(code, message);
        }
        return value;
    }
}
