package io.github.wxmc.domain.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.PayMethod;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PaymentOrderTest {

    private static final Instant NOW = Instant.parse("2026-12-06T03:00:00Z");

    private static PaymentOrder.Builder baseBuilder() {
        return PaymentOrder.builder()
            .id(1001L)
            .outTradeNo("wxmc20261206000000001")
            .merchantId(88L)
            .storeId(5L)
            .appId("wx1234567890abcdef")
            .channel(ChannelType.WECHAT_PAY)
            .payMethod(PayMethod.JSAPI)
            .amount(Money.ofCents(10000))
            .feeRateBp(60)
            .description("招牌拿铁 x2")
            .payerOpenId("oOpenId")
            .createdAt(NOW)
            .expireAt(NOW.plus(Duration.ofHours(2)));
    }

    private static PaymentOrder paidOrder() {
        PaymentOrder order = baseBuilder().build();
        order.markPrepayCreated(OrderSource.QUERY, NOW);
        order.markPaid(Money.ofCents(10000), "4200001", OrderSource.CALLBACK, NOW.plusSeconds(10));
        return order;
    }

    @Test
    @DisplayName("建单：单号与金额必须合法，手续费按费率快照计算")
    void createValidatesAndSnapshotsFee() {
        PaymentOrder order = baseBuilder().build();
        assertThat(order.status()).isEqualTo(OrderStatus.CREATED);
        assertThat(order.feeAmount().cents()).isEqualTo(60L);
        assertThat(order.refundableBalance()).isEqualTo(Money.ZERO);

        assertThatThrownBy(() -> baseBuilder().outTradeNo("bad no").build())
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.PARAM_INVALID);
        assertThatThrownBy(() -> baseBuilder().amount(Money.ofCents(-1)).build())
            .isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("prepay 幂等：同一订单重复下发 prepay_id 只迁移一次状态")
    void prepayIsIdempotent() {
        PaymentOrder order = baseBuilder().build();
        assertThat(order.markPrepayCreated(OrderSource.QUERY, NOW)).isPresent();
        assertThat(order.status()).isEqualTo(OrderStatus.PAYING);
        assertThat(order.markPrepayCreated(OrderSource.QUERY, NOW)).isEmpty();
        assertThat(order.version()).isEqualTo(1);
    }

    @Test
    @DisplayName("支付成功：重复回调（同渠道单号）幂等，不同渠道单号冲突")
    void paySucceededIdempotentAndConflict() {
        PaymentOrder order = paidOrder();
        assertThat(order.status()).isEqualTo(OrderStatus.PAID);
        assertThat(order.paidAt()).isEqualTo(NOW.plusSeconds(10));
        assertThat(order.transactionId()).isEqualTo("4200001");

        assertThat(order.markPaid(Money.ofCents(10000), "4200001", OrderSource.CALLBACK, NOW.plusSeconds(30)))
            .isEmpty();
        assertThatThrownBy(() -> order.markPaid(Money.ofCents(10000), "4200002", OrderSource.CALLBACK, NOW))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.ORDER_ALREADY_PAID);
    }

    @Test
    @DisplayName("渠道金额与本地不一致：拒绝入账，转人工核查（差异码 D03 场景）")
    void amountMismatchRejected() {
        PaymentOrder order = baseBuilder().build();
        order.markPrepayCreated(OrderSource.QUERY, NOW);
        assertThatThrownBy(() -> order.markPaid(Money.ofCents(9999), "4200001", OrderSource.CALLBACK, NOW))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.ORDER_AMOUNT_INVALID);
        assertThat(order.status()).isEqualTo(OrderStatus.PAYING);
    }

    @Test
    @DisplayName("支付失败后可被迟到回调救回（微信超时但实际成功）")
    void payFailedThenLateSuccess() {
        PaymentOrder order = baseBuilder().build();
        order.markPrepayCreated(OrderSource.QUERY, NOW);
        assertThat(order.markPayFailed("USERPAYING 超时", OrderSource.QUERY, NOW)).isPresent();
        assertThat(order.status()).isEqualTo(OrderStatus.PAY_FAILED);
        assertThat(order.markPaid(Money.ofCents(10000), "4200009", OrderSource.QUERY, NOW.plusSeconds(60)))
            .isPresent();
        assertThat(order.status()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    @DisplayName("已收款订单不允许关闭：钱在却关单会掩盖资金流入")
    void cannotClosePaidOrder() {
        PaymentOrder order = paidOrder();
        assertThatThrownBy(() -> order.close("超时", OrderSource.MANUAL, NOW))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.ORDER_CLOSED);
    }

    @Test
    @DisplayName("关闭幂等，且 CLOSED 后不允许再变 PAID（必须走对账长款补录）")
    void closeIsTerminal() {
        PaymentOrder order = baseBuilder().build();
        assertThat(order.close("超时未支付", OrderSource.QUERY, NOW.plus(Duration.ofHours(3)))).isPresent();
        assertThat(order.close("超时未支付", OrderSource.QUERY, NOW)).isEmpty();
        assertThat(order.status()).isEqualTo(OrderStatus.CLOSED);
        assertThat(order.closedAt()).isNotNull();
        assertThatThrownBy(() -> order.markPaid(Money.ofCents(10000), "4200001", OrderSource.CALLBACK, NOW))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.ORDER_STATE_ILLEGAL);
    }

    @Test
    @DisplayName("部分退款 ×3 后全额：累计退款不超过已付，状态依次收敛")
    void partialRefundsAccumulate() {
        PaymentOrder order = paidOrder();
        assertThat(order.requestRefund(Money.ofCents(3000), OrderSource.MANUAL, NOW)).isPresent();
        assertThat(order.status()).isEqualTo(OrderStatus.REFUNDING);
        assertThat(order.refundSucceeded(Money.ofCents(3000), OrderSource.CALLBACK, NOW)).isPresent();
        assertThat(order.status()).isEqualTo(OrderStatus.PARTIAL_REFUNDED);
        assertThat(order.refundableBalance().cents()).isEqualTo(7000L);

        order.requestRefund(Money.ofCents(4000), OrderSource.MANUAL, NOW);
        order.refundSucceeded(Money.ofCents(4000), OrderSource.CALLBACK, NOW);
        assertThat(order.status()).isEqualTo(OrderStatus.PARTIAL_REFUNDED);
        assertThat(order.refundableBalance().cents()).isEqualTo(3000L);

        order.requestRefund(Money.ofCents(3000), OrderSource.MANUAL, NOW);
        order.refundSucceeded(Money.ofCents(3000), OrderSource.CALLBACK, NOW);
        assertThat(order.status()).isEqualTo(OrderStatus.REFUNDED);
        assertThat(order.refundableBalance()).isEqualTo(Money.ZERO);
        assertThat(order.status().isTerminal()).isTrue();
    }

    @Test
    @DisplayName("退款金额超过可退余额：服务端拒绝（40002）")
    void refundBeyondBalanceRejected() {
        PaymentOrder order = paidOrder();
        assertThatThrownBy(() -> order.requestRefund(Money.ofCents(10001), OrderSource.MANUAL, NOW))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.REFUND_AMOUNT_EXCEEDED);
        assertThatThrownBy(() -> order.requestRefund(Money.ZERO, OrderSource.MANUAL, NOW))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> order.requestRefund(Money.ofCents(-1), OrderSource.MANUAL, NOW))
            .isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("未支付订单不能发起退款")
    void refundRequiresPaidOrder() {
        PaymentOrder order = baseBuilder().build();
        assertThatThrownBy(() -> order.requestRefund(Money.ofCents(100), OrderSource.MANUAL, NOW))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.ORDER_STATE_ILLEGAL);
    }

    @Test
    @DisplayName("退款失败退回上一状态；退款成功回调重复幂等")
    void refundFailureRollsBackState() {
        PaymentOrder order = paidOrder();
        order.requestRefund(Money.ofCents(5000), OrderSource.MANUAL, NOW);
        assertThat(order.refundFailed("NOTENOUGH", OrderSource.CALLBACK, NOW)).isPresent();
        assertThat(order.status()).isEqualTo(OrderStatus.PAID);

        order.requestRefund(Money.ofCents(5000), OrderSource.MANUAL, NOW);
        order.refundSucceeded(Money.ofCents(5000), OrderSource.CALLBACK, NOW);
        assertThat(order.status()).isEqualTo(OrderStatus.PARTIAL_REFUNDED);
        assertThat(order.refundSucceeded(Money.ofCents(5000), OrderSource.CALLBACK, NOW)).isEmpty();

        PaymentOrder notRefunding = paidOrder();
        assertThat(notRefunding.refundFailed("x", OrderSource.CALLBACK, NOW)).isEmpty();
    }

    @Test
    @DisplayName("重构历史状态时必须守住不变式：REFUNDED 必然全额、PAID 必须有渠道单号")
    void restoreEnforcesInvariants() {
        Instant paidAt = NOW;
        assertThatThrownBy(() -> baseBuilder().status(OrderStatus.REFUNDED)
            .paidAmount(Money.ofCents(10000)).refundedAmount(Money.ofCents(9000)).paidAt(paidAt)
            .transactionId("4200001").build())
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("全额退款");
        assertThatThrownBy(() -> baseBuilder().status(OrderStatus.PAID)
            .paidAmount(Money.ofCents(10000)).paidAt(paidAt).build())
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("渠道单号");
        assertThatThrownBy(() -> baseBuilder().status(OrderStatus.PAID)
            .paidAmount(Money.ofCents(5000)).paidAt(paidAt).transactionId("x")
            .refundedAmount(Money.ofCents(6000)).build())
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> baseBuilder().paidAmount(Money.ofCents(20000)).build())
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("不得超过订单金额");
        assertThatThrownBy(() -> baseBuilder().status(OrderStatus.CLOSED).build())
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("关闭时间");
    }

    @Test
    @DisplayName("查单补偿与超时关单判定")
    void compensationAndExpiry() {
        PaymentOrder order = baseBuilder().build();
        order.markPrepayCreated(OrderSource.QUERY, NOW);
        assertThat(order.needsQueryCompensation(NOW.plusSeconds(59), Duration.ofSeconds(60))).isFalse();
        assertThat(order.needsQueryCompensation(NOW.plusSeconds(61), Duration.ofSeconds(60))).isTrue();
        assertThat(order.isExpired(NOW.plus(Duration.ofHours(1)))).isFalse();
        assertThat(order.isExpired(NOW.plus(Duration.ofHours(3)))).isTrue();
    }

    @Test
    @DisplayName("迟到回调不得穿越终态：状态机拒绝非法迁移")
    void stateMachineRejectsIllegal() {
        assertThat(OrderStateMachine.allows(OrderStatus.CLOSED, OrderEvent.PAY_SUCCEEDED)).isFalse();
        assertThat(OrderStateMachine.allows(OrderStatus.REFUNDED, OrderEvent.REFUND_REQUESTED)).isFalse();
        assertThat(OrderStateMachine.allows(OrderStatus.PAID, OrderEvent.PAY_FAILED)).isFalse();
        assertThat(OrderStateMachine.allows(OrderStatus.PAYING, OrderEvent.PAY_SUCCEEDED)).isTrue();
        assertThat(OrderStateMachine.allowedEvents(OrderStatus.CREATED))
            .containsExactlyInAnyOrder(OrderEvent.PREPAY_CREATED, OrderEvent.PAY_SUCCEEDED,
                OrderEvent.PAY_FAILED, OrderEvent.ORDER_CLOSED);
        assertThatThrownBy(() -> OrderStateMachine.requireAllowed(OrderStatus.CLOSED, OrderEvent.PAY_SUCCEEDED))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.ORDER_STATE_ILLEGAL);
    }

    @Test
    @DisplayName("迁移记录携带来源与明细，便于对账/查单/人工区分")
    void transitionCarriesProvenance() {
        PaymentOrder order = paidOrder();
        var transition = order.requestRefund(Money.ofCents(100), OrderSource.MANUAL, NOW.plusSeconds(1))
            .orElseThrow();
        assertThat(transition.from()).isEqualTo(OrderStatus.PAID);
        assertThat(transition.to()).isEqualTo(OrderStatus.REFUNDING);
        assertThat(transition.event()).isEqualTo(OrderEvent.REFUND_REQUESTED);
        assertThat(transition.source()).isEqualTo(OrderSource.MANUAL);
        assertThat(transition.changed()).isTrue();
        assertThat(transition.detail()).contains("1.00");
    }
}
