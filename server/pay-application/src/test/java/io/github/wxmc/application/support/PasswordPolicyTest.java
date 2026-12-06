package io.github.wxmc.application.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.github.wxmc.application.TestErrors;
import io.github.wxmc.domain.common.ErrorCodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 口令策略（企划书 11.2）。
 *
 * <p>刻意不做 90 天强制轮换（NIST SP 800-63B），约束的是长度、字典与相似度。</p>
 */
class PasswordPolicyTest {

    @Test
    @DisplayName("长度：< 12 位拒绝，> 128 位拒绝，正好 12 位放行")
    void lengthBoundaries() {
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> PasswordPolicy.validate(null, "u1"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> PasswordPolicy.validate("Ab1!Ab1!Ab1", "u1"));
        assertThatCode(() -> PasswordPolicy.validate("Ab1!Ab1!Ab1!", "u1")).doesNotThrowAnyException();
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> PasswordPolicy.validate("A1!" + "x".repeat(126), "u1"));
    }

    @Test
    @DisplayName("口令不得包含用户名（大小写不敏感）")
    void passwordMustNotContainUsername() {
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> PasswordPolicy.validate("FinancE-Str0ng!1", "finance"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> PasswordPolicy.validate("xx-Admin-Str0ng!1", "ADMIN"));
        assertThatCode(() -> PasswordPolicy.validate("Str0ng!Passw0rdX", "finance")).doesNotThrowAnyException();
        assertThatCode(() -> PasswordPolicy.validate("Str0ng!Passw0rdX", null)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("常见弱口令（含内置字典）一律拒绝")
    void weakPasswordsAreRejected() {
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> PasswordPolicy.validate("Password123!", "u1"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> PasswordPolicy.validate("WECHATPAY123", "u1"));
    }

    @Test
    @DisplayName("全同字符或连续序列（含倒序）拒绝：这类口令长度再长也没有熵")
    void repeatedAndSequentialPasswordsAreRejected() {
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> PasswordPolicy.validate("aaaaaaaaaaaaaa", "u1"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> PasswordPolicy.validate("abcdefghijklmnop", "u1"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> PasswordPolicy.validate("zyxwvutsrqponmlk", "u1"));
    }

    @Test
    @DisplayName("字符类不足三类拒绝（纯小写 + 数字仍不够）")
    void characterClassRequirement() {
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> PasswordPolicy.validate("alllowercaseonly", "u1"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> PasswordPolicy.validate("lowercaseand123", "u1"));
        assertThatCode(() -> PasswordPolicy.validate("lowerUPPER12345", "u1")).doesNotThrowAnyException();
        assertThatCode(() -> PasswordPolicy.validate("lower12345!@#$", "u1")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("策略常量与企划书一致（12 位下限、128 位上限）")
    void constantsMatchSpecification() {
        assertThat(PasswordPolicy.MIN_LENGTH).isEqualTo(12);
        assertThat(PasswordPolicy.MAX_LENGTH).isEqualTo(128);
    }
}
