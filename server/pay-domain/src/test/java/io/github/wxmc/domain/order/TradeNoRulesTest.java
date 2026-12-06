package io.github.wxmc.domain.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.domain.common.DomainException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class TradeNoRulesTest {

    @ParameterizedTest
    @DisplayName("合规单号：6~32 位数字/字母/下划线/短横线/竖线")
    @ValueSource(strings = {"abc123", "WXMC_2026-12-06|001", "12345678901234567890123456789012"})
    void acceptsValid(String tradeNo) {
        assertThat(TradeNoRules.requireValid(tradeNo, "out_trade_no")).isEqualTo(tradeNo);
    }

    @ParameterizedTest
    @DisplayName("非法单号：过短、过长、空格、中文、特殊符号")
    @ValueSource(strings = {"abc12", "123456789012345678901234567890123", "abc 123", "单号123456", "abc#123", ""})
    void rejectsInvalid(String tradeNo) {
        assertThatThrownBy(() -> TradeNoRules.requireValid(tradeNo, "out_trade_no"))
            .isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("null 单号拒绝")
    void rejectsNull() {
        assertThatThrownBy(() -> TradeNoRules.requireValid(null, "out_trade_no"))
            .isInstanceOf(DomainException.class);
    }
}
