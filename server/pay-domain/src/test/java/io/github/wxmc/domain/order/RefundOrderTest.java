package io.github.wxmc.domain.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.refund.RefundOrder;
import io.github.wxmc.domain.refund.RefundStatus;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RefundOrderTest {

    private static final Instant NOW = Instant.parse("2026-12-06T03:00:00Z");

    private static RefundOrder.Builder base() {
        return RefundOrder.builder()
            .id(7L)
            .outRefundNo("rf202612060000001")
            .paymentOrderId(1001L)
            .outTradeNo("wxmc20261206000000001")
            .amount(Money.ofCents(3000))
            .reason("口味不满意")
            .operatorId("7")
            .createdAt(NOW);
    }

    @Test
    @DisplayName("建单：金额必须为正，单号必须合法")
    void createValidation() {
        RefundOrder refund = base().build();
        assertThat(refund.status()).isEqualTo(RefundStatus.CREATED);
        assertThat(refund.amount().cents()).isEqualTo(3000L);
        assertThatThrownBy(() -> base().amount(Money.ZERO).build())
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.REFUND_AMOUNT_EXCEEDED);
        assertThatThrownBy(() -> base().outRefundNo("x").build()).isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("状态流转：CREATED → PROCESSING → SUCCESS，重复成功回调幂等")
    void successFlow() {
        RefundOrder refund = base().build();
        assertThat(refund.markProcessing()).isPresent();
        assertThat(refund.markProcessing()).isEmpty();
        assertThat(refund.markSuccess("503000001", NOW.plusSeconds(5))).isPresent();
        assertThat(refund.status()).isEqualTo(RefundStatus.SUCCESS);
        assertThat(refund.finishedAt()).isEqualTo(NOW.plusSeconds(5));
        assertThat(refund.markSuccess("503000001", NOW)).isEmpty();
        assertThatThrownBy(() -> refund.markSuccess("503000002", NOW)).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> refund.markFailed("x", NOW))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.REFUND_STATE_ILLEGAL);
    }

    @Test
    @DisplayName("失败终态不可自动翻转（防止对账失真），重复失败幂等")
    void failureIsTerminal() {
        RefundOrder refund = base().build();
        refund.markProcessing();
        assertThat(refund.markFailed("NOTENOUGH", NOW.plusSeconds(1))).isPresent();
        assertThat(refund.status()).isEqualTo(RefundStatus.FAILED);
        assertThat(refund.failureCode()).isEqualTo("NOTENOUGH");
        assertThat(refund.markFailed("NOTENOUGH", NOW)).isEmpty();
        assertThatThrownBy(() -> refund.markSuccess("503", NOW)).isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("终态退款单必须有完成时间")
    void terminalRequiresFinishedAt() {
        assertThatThrownBy(() -> base().status(RefundStatus.SUCCESS).channelRefundId("503").build())
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("完成时间");
    }

    @Test
    @DisplayName("CREATED 之外的退款单不能重复置为 PROCESSING")
    void processingOnlyFromCreated() {
        RefundOrder refund = base().build();
        refund.markProcessing();
        refund.markFailed("err", NOW);
        assertThatThrownBy(refund::markProcessing).isInstanceOf(DomainException.class);
    }
}
