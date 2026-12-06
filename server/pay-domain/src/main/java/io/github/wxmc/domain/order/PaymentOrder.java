package io.github.wxmc.domain.order;

import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.PayMethod;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.money.Rate;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * 支付单聚合根。所有状态变更都必须经过本类的方法，且每次都产出 {@link OrderStateTransition}。
 *
 * <p><b>不变式</b>（构建与每次变更后校验）：</p>
 * <ol>
 *   <li>{@code 0 <= refundedAmount <= paidAmount <= amount}；</li>
 *   <li>REFUNDED 状态必然 {@code refundedAmount == paidAmount}；</li>
 *   <li>PAID 之后不可回退到 PAYING / CREATED；</li>
 *   <li>同一订单只有一个渠道单号（{@code transaction_id}）。</li>
 * </ol>
 *
 * <p><b>幂等语义</b>：重复事件返回 {@link Optional#empty()}，表示"没有发生变化"，
 * 由应用层决定是否记录一次幂等命中；只有"冲突"才抛异常。</p>
 */
public final class PaymentOrder {

    private long id;
    private final String outTradeNo;
    private final long merchantId;
    private final Long storeId;
    private final String appId;
    private final String subAppId;
    private final String tenantId;
    private final ChannelType channel;
    private final PayMethod payMethod;
    private final Money amount;
    private final Money feeAmount;
    private final int feeRateBp;
    private final String description;
    private final String payerOpenId;
    private final String attach;
    private final Instant createdAt;
    private final Instant expireAt;

    private OrderStatus status;
    private Money paidAmount;
    private Money refundedAmount;
    private String transactionId;
    private String prepayId;
    private Instant paidAt;
    private Instant closedAt;
    private String closeReason;
    private int version;

    private PaymentOrder(Builder builder) {
        this.id = builder.id;
        this.outTradeNo = TradeNoRules.requireValid(builder.outTradeNo, "out_trade_no");
        this.merchantId = builder.merchantId;
        this.storeId = builder.storeId;
        this.appId = Objects.requireNonNull(builder.appId, "appId");
        this.subAppId = builder.subAppId;
        this.tenantId = builder.tenantId == null ? "0" : builder.tenantId;
        this.channel = Objects.requireNonNull(builder.channel, "channel");
        this.payMethod = Objects.requireNonNull(builder.payMethod, "payMethod");
        this.amount = Objects.requireNonNull(builder.amount, "amount");
        this.feeRateBp = builder.feeRateBp;
        this.feeAmount = Rate.ofBasisPoints(builder.feeRateBp).feeFor(builder.amount);
        this.description = builder.description;
        this.payerOpenId = builder.payerOpenId;
        this.attach = builder.attach;
        this.createdAt = Objects.requireNonNull(builder.createdAt, "createdAt");
        this.expireAt = builder.expireAt;
        this.status = Objects.requireNonNull(builder.status, "status");
        this.paidAmount = builder.paidAmount == null ? Money.ZERO : builder.paidAmount;
        this.refundedAmount = builder.refundedAmount == null ? Money.ZERO : builder.refundedAmount;
        this.transactionId = builder.transactionId;
        this.prepayId = builder.prepayId;
        this.paidAt = builder.paidAt;
        this.closedAt = builder.closedAt;
        this.closeReason = builder.closeReason;
        this.version = builder.version;
        validateInvariants();
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 不变式校验。拆成两个方法是为了让每条规则都能被单独读懂——
     * 资金系统里"校验逻辑一锅烩"是漏掉某条规则的常见原因。
     */
    private void validateInvariants() {
        validateAmounts();
        validateStatusConsistency();
    }

    private void validateAmounts() {
        if (refundedAmount.isNegative() || paidAmount.isNegative()) {
            throw new DomainException(ErrorCodes.ORDER_AMOUNT_INVALID, "金额不能为负");
        }
        if (paidAmount.isGreaterThan(amount)) {
            throw new DomainException(ErrorCodes.ORDER_AMOUNT_INVALID, "已付金额不得超过订单金额");
        }
        if (refundedAmount.isGreaterThan(paidAmount)) {
            throw new DomainException(ErrorCodes.REFUND_AMOUNT_EXCEEDED, "累计退款金额不得超过已付金额");
        }
    }

    private void validateStatusConsistency() {
        if (status.isPaidLike() && paidAt == null) {
            throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL, "已支付订单必须记录支付时间");
        }
        if (status.isPaidLike() && transactionId == null) {
            throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL, "已支付订单必须有渠道单号");
        }
        if (status == OrderStatus.PAID && refundedAmount.isPositive()) {
            throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL, "PAID 状态不应存在已成功退款");
        }
        if (status == OrderStatus.PARTIAL_REFUNDED
            && (refundedAmount.isZero() || refundedAmount.equals(paidAmount))) {
            throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL, "PARTIAL_REFUNDED 要求部分退款");
        }
        if (status == OrderStatus.REFUNDED && !refundedAmount.equals(paidAmount)) {
            throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL, "REFUNDED 状态必须全额退款");
        }
        if (status == OrderStatus.CLOSED) {
            validateClosed();
        }
    }

    private void validateClosed() {
        if (closedAt == null) {
            throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL, "关闭订单必须记录关闭时间");
        }
        if (paidAmount.isPositive()) {
            throw new DomainException(ErrorCodes.ORDER_STATE_ILLEGAL, "已收款订单不能关闭，应走退款");
        }
    }

    // ------------------------------------------------------------------
    // 状态变更（每条路径都返回"发生了什么"，空表示幂等命中）
    // ------------------------------------------------------------------

    /** 取得渠道支付凭证。重复调用是幂等的（同一订单换 prepay_id 属正常重试）。 */
    public Optional<OrderStateTransition> markPrepayCreated(OrderSource source, Instant at) {
        return markPrepayCreated(null, source, at);
    }

    /**
     * 取得渠道支付凭证并记录 prepay_id。
     *
     * <p>prepay_id 有效期 2 小时且不能被并发复用（企划书 10.1 ③）：
     * 每次拉起支付都应重新下单，这里只做"最后一次下发的凭证"留痕，供排查"用户付不了"类问题。</p>
     */
    public Optional<OrderStateTransition> markPrepayCreated(String newPrepayId, OrderSource source, Instant at) {
        if (status == OrderStatus.PAYING) {
            if (newPrepayId != null && !newPrepayId.equals(this.prepayId)) {
                // 换发凭证是"内容更新"而不是状态迁移：版本必须增长，否则仓储的乐观锁
                // （expectedVersion = 领域版本 − 1）永远命中不了，新 prepay_id 落不了库，
                // 排查"用户付不了"时看到的会是上一次的过期凭证。
                this.prepayId = newPrepayId;
                this.version++;
            }
            return Optional.empty();
        }
        OrderStateMachine.requireAllowed(status, OrderEvent.PREPAY_CREATED);
        this.prepayId = newPrepayId;
        return Optional.of(transitionTo(OrderStatus.PAYING, OrderEvent.PREPAY_CREATED, source, at, "prepay_id 已下发"));
    }

    /**
     * 渠道确认收款。
     *
     * @param channelPaidAmount 渠道返回的实付金额，必须与本地单金额一致，否则转人工核查（差异码 D03）
     */
    public Optional<OrderStateTransition> markPaid(Money channelPaidAmount, String channelTransactionId,
                                                   OrderSource source, Instant at) {
        Objects.requireNonNull(channelPaidAmount, "channelPaidAmount");
        String txId = Objects.requireNonNull(channelTransactionId, "channelTransactionId");
        if (status.isPaidLike()) {
            if (txId.equals(transactionId)) {
                // 回调重复推送：四道闸第 2 道在此处收口
                return Optional.empty();
            }
            throw new DomainException(ErrorCodes.ORDER_ALREADY_PAID,
                "订单已支付且渠道单号不一致，需人工核查: " + transactionId + " vs " + txId);
        }
        if (!channelPaidAmount.equals(amount)) {
            throw new DomainException(ErrorCodes.ORDER_AMOUNT_INVALID,
                "渠道实付金额与本地不一致（本地 " + amount.toYuanString() + "，渠道 " + channelPaidAmount.toYuanString() + "），需人工核查");
        }
        OrderStateMachine.requireAllowed(status, OrderEvent.PAY_SUCCEEDED);
        this.paidAmount = channelPaidAmount;
        this.transactionId = txId;
        this.paidAt = at;
        return Optional.of(transitionTo(OrderStatus.PAID, OrderEvent.PAY_SUCCEEDED, source, at,
            "渠道单号 " + txId));
    }

    /** 渠道明确返回失败（如 NOTPAY + 用户取消、下单参数被拒）。 */
    public Optional<OrderStateTransition> markPayFailed(String reason, OrderSource source, Instant at) {
        if (status == OrderStatus.PAY_FAILED) {
            return Optional.empty();
        }
        OrderStateMachine.requireAllowed(status, OrderEvent.PAY_FAILED);
        return Optional.of(transitionTo(OrderStatus.PAY_FAILED, OrderEvent.PAY_FAILED, source, at,
            reason == null ? "" : reason));
    }

    /** 关闭订单。已收款订单不允许关闭（必须退款），避免"钱在却把单关了"。 */
    public Optional<OrderStateTransition> close(String reason, OrderSource source, Instant at) {
        if (status == OrderStatus.CLOSED) {
            return Optional.empty();
        }
        if (status.isPaidLike()) {
            throw new DomainException(ErrorCodes.ORDER_CLOSED, "订单已收款，不能关闭，应发起退款");
        }
        OrderStateMachine.requireAllowed(status, OrderEvent.ORDER_CLOSED);
        this.closedAt = at;
        this.closeReason = reason;
        return Optional.of(transitionTo(OrderStatus.CLOSED, OrderEvent.ORDER_CLOSED, source, at,
            reason == null ? "" : reason));
    }

    /**
     * 占用可退余额并发起退款。
     *
     * @param refundAmount 本次退款金额，必须 ≤ 可退余额
     */
    public Optional<OrderStateTransition> requestRefund(Money refundAmount, OrderSource source, Instant at) {
        Objects.requireNonNull(refundAmount, "refundAmount");
        if (!refundAmount.isPositive()) {
            throw new DomainException(ErrorCodes.REFUND_AMOUNT_EXCEEDED, "退款金额必须大于 0");
        }
        // 先判状态再判余额：未支付的单退款，应得到"状态不允许"，而不是"余额不足"，
        // 否则前端会把配置错误误导成金额错误。
        OrderStateMachine.requireAllowed(status, OrderEvent.REFUND_REQUESTED);
        if (refundAmount.isGreaterThan(refundableBalance())) {
            throw new DomainException(ErrorCodes.REFUND_AMOUNT_EXCEEDED,
                "退款金额超过可退余额（可退 " + refundableBalance().toYuanString() + "）");
        }
        return Optional.of(transitionTo(OrderStatus.REFUNDING, OrderEvent.REFUND_REQUESTED, source, at,
            "退款金额 " + refundAmount.toYuanString()));
    }

    /** 渠道确认退款成功，按累计退款额推导 PAID / PARTIAL_REFUNDED / REFUNDED。 */
    public Optional<OrderStateTransition> refundSucceeded(Money refundAmount, OrderSource source, Instant at) {
        Objects.requireNonNull(refundAmount, "refundAmount");
        if (!refundAmount.isPositive()) {
            throw new DomainException(ErrorCodes.REFUND_AMOUNT_EXCEEDED, "退款金额必须大于 0");
        }
        if (status != OrderStatus.REFUNDING) {
            if (status == OrderStatus.PARTIAL_REFUNDED || status == OrderStatus.REFUNDED) {
                // 退款可能"先成功后收到回调"，重复推送按幂等处理
                Money expected = refundedAmount.plus(refundAmount);
                if (expected.isGreaterThan(paidAmount)) {
                    throw new DomainException(ErrorCodes.REFUND_AMOUNT_EXCEEDED,
                        "重复退款回调导致累计退款超过已付金额");
                }
                return Optional.empty();
            }
            throw new DomainException(ErrorCodes.REFUND_STATE_ILLEGAL,
                "当前状态 " + status + " 不允许确认退款成功");
        }
        Money nextRefunded = refundedAmount.plus(refundAmount);
        if (nextRefunded.isGreaterThan(paidAmount)) {
            throw new DomainException(ErrorCodes.REFUND_AMOUNT_EXCEEDED,
                "累计退款 " + nextRefunded.toYuanString() + " 超过已付 " + paidAmount.toYuanString());
        }
        this.refundedAmount = nextRefunded;
        OrderStatus target = nextRefunded.equals(paidAmount) ? OrderStatus.REFUNDED : OrderStatus.PARTIAL_REFUNDED;
        return Optional.of(transitionTo(target, OrderEvent.REFUND_SUCCEEDED, source, at,
            "退款金额 " + refundAmount.toYuanString() + "，累计 " + nextRefunded.toYuanString()));
    }

    /** 渠道确认退款终结失败，订单退回"已付"或"部分退款"状态。 */
    public Optional<OrderStateTransition> refundFailed(String reason, OrderSource source, Instant at) {
        if (status != OrderStatus.REFUNDING) {
            return Optional.empty();
        }
        OrderStatus target = refundedAmount.isZero() ? OrderStatus.PAID : OrderStatus.PARTIAL_REFUNDED;
        return Optional.of(transitionTo(target, OrderEvent.REFUND_FAILED, source, at,
            reason == null ? "" : reason));
    }

    private OrderStateTransition transitionTo(OrderStatus target, OrderEvent event, OrderSource source,
                                              Instant at, String detail) {
        OrderStatus from = this.status;
        this.status = target;
        this.version++;
        validateInvariants();
        return new OrderStateTransition(id, from, target, event, source, at, detail);
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /** 可退余额 = 已付 − 已成功退款。在途退款需由应用层额外扣除（并发退款场景）。 */
    public Money refundableBalance() {
        return paidAmount.minus(refundedAmount);
    }

    public boolean isRefundable() {
        return status.isPaidLike() && refundableBalance().isPositive();
    }

    /** PAYING 超过阈值未终态 → 主动查单补偿的候选（四道闸第三道）。 */
    public boolean needsQueryCompensation(Instant now, java.time.Duration stuckThreshold) {
        return status == OrderStatus.PAYING && !createdAt.plus(stuckThreshold).isAfter(now);
    }

    /** 是否已过期（用于超时关单）。 */
    public boolean isExpired(Instant now) {
        return expireAt != null && !expireAt.isAfter(now);
    }

    /**
     * 回填主键（仅供仓储在 INSERT 成功后调用）。
     *
     * <p>领域对象主键由数据库自增产生，而状态流水需要 {@code orderId}，
     * 因此允许仓储在插入后回填一次；除此之外任何地方都不得修改主键。</p>
     */
    public void assignId(long value) {
        if (this.id != 0L) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "订单主键已存在，禁止重复回填");
        }
        this.id = value;
    }

    public long id() {
        return id;
    }

    public String outTradeNo() {
        return outTradeNo;
    }

    public long merchantId() {
        return merchantId;
    }

    public Long storeId() {
        return storeId;
    }

    public String appId() {
        return appId;
    }

    public String subAppId() {
        return subAppId;
    }

    public String tenantId() {
        return tenantId;
    }

    public ChannelType channel() {
        return channel;
    }

    public PayMethod payMethod() {
        return payMethod;
    }

    public Money amount() {
        return amount;
    }

    public Money feeAmount() {
        return feeAmount;
    }

    public int feeRateBp() {
        return feeRateBp;
    }

    public String description() {
        return description;
    }

    public String payerOpenId() {
        return payerOpenId;
    }

    public String attach() {
        return attach;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant expireAt() {
        return expireAt;
    }

    public OrderStatus status() {
        return status;
    }

    public Money paidAmount() {
        return paidAmount;
    }

    public Money refundedAmount() {
        return refundedAmount;
    }

    public String transactionId() {
        return transactionId;
    }

    public String prepayId() {
        return prepayId;
    }

    public Instant paidAt() {
        return paidAt;
    }

    public Instant closedAt() {
        return closedAt;
    }

    public String closeReason() {
        return closeReason;
    }

    public int version() {
        return version;
    }

    /** 用于持久化层的构造器：恢复历史状态时使用，不做迁移校验。 */
    public static final class Builder {

        private long id;
        private String outTradeNo;
        private long merchantId;
        private Long storeId;
        private String appId;
        private String subAppId;
        private String tenantId;
        private ChannelType channel;
        private PayMethod payMethod;
        private Money amount;
        private int feeRateBp;
        private String description;
        private String payerOpenId;
        private String attach;
        private Instant createdAt;
        private Instant expireAt;
        private OrderStatus status = OrderStatus.CREATED;
        private Money paidAmount = Money.ZERO;
        private Money refundedAmount = Money.ZERO;
        private String transactionId;
        private String prepayId;
        private Instant paidAt;
        private Instant closedAt;
        private String closeReason;
        private int version;

        private Builder() {
        }

        public Builder id(long value) {
            this.id = value;
            return this;
        }

        public Builder outTradeNo(String value) {
            this.outTradeNo = value;
            return this;
        }

        public Builder merchantId(long value) {
            this.merchantId = value;
            return this;
        }

        public Builder storeId(Long value) {
            this.storeId = value;
            return this;
        }

        public Builder appId(String value) {
            this.appId = value;
            return this;
        }

        public Builder subAppId(String value) {
            this.subAppId = value;
            return this;
        }

        public Builder tenantId(String value) {
            this.tenantId = value;
            return this;
        }

        public Builder channel(ChannelType value) {
            this.channel = value;
            return this;
        }

        public Builder payMethod(PayMethod value) {
            this.payMethod = value;
            return this;
        }

        public Builder amount(Money value) {
            this.amount = value;
            return this;
        }

        public Builder feeRateBp(int value) {
            this.feeRateBp = value;
            return this;
        }

        public Builder description(String value) {
            this.description = value;
            return this;
        }

        public Builder payerOpenId(String value) {
            this.payerOpenId = value;
            return this;
        }

        public Builder attach(String value) {
            this.attach = value;
            return this;
        }

        public Builder createdAt(Instant value) {
            this.createdAt = value;
            return this;
        }

        public Builder expireAt(Instant value) {
            this.expireAt = value;
            return this;
        }

        public Builder status(OrderStatus value) {
            this.status = value;
            return this;
        }

        public Builder paidAmount(Money value) {
            this.paidAmount = value;
            return this;
        }

        public Builder refundedAmount(Money value) {
            this.refundedAmount = value;
            return this;
        }

        public Builder transactionId(String value) {
            this.transactionId = value;
            return this;
        }

        public Builder prepayId(String value) {
            this.prepayId = value;
            return this;
        }

        public Builder paidAt(Instant value) {
            this.paidAt = value;
            return this;
        }

        public Builder closedAt(Instant value) {
            this.closedAt = value;
            return this;
        }

        public Builder closeReason(String value) {
            this.closeReason = value;
            return this;
        }

        public Builder version(int value) {
            this.version = value;
            return this;
        }

        public PaymentOrder build() {
            return new PaymentOrder(this);
        }
    }
}
