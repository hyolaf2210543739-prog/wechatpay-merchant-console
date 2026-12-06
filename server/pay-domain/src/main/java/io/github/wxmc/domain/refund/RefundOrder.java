package io.github.wxmc.domain.refund;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.TradeNoRules;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * 退款单聚合。
 *
 * <p>为什么退款要独立成单而不是"改支付单的一个字段"：
 * 一次支付可能对应多次部分退款，且每次退款都有自己的渠道单号、失败原因与操作人。
 * 只有独立成单，退款争议才能逐笔解释（企划书 13.6 数据溯源）。</p>
 */
public final class RefundOrder {

    private long id;
    private final String outRefundNo;
    private final long paymentOrderId;
    private final String outTradeNo;
    private final String tenantId;
    private final Money amount;
    private final String reason;
    private final String operatorId;
    private final Instant createdAt;
    private final boolean requiresApproval;

    private RefundStatus status;
    private String channelRefundId;
    private String failureCode;
    private Instant finishedAt;
    private String approvedBy;
    private Instant approvedAt;
    private int version;

    private RefundOrder(Builder builder) {
        this.id = builder.id;
        this.outRefundNo = TradeNoRules.requireValid(builder.outRefundNo, "out_refund_no");
        this.paymentOrderId = builder.paymentOrderId;
        this.outTradeNo = TradeNoRules.requireValid(builder.outTradeNo, "out_trade_no");
        this.tenantId = builder.tenantId == null ? "0" : builder.tenantId;
        this.amount = Objects.requireNonNull(builder.amount, "amount");
        if (!builder.amount.isPositive()) {
            throw new DomainException(ErrorCodes.REFUND_AMOUNT_EXCEEDED, "退款金额必须大于 0");
        }
        this.reason = builder.reason;
        this.operatorId = builder.operatorId;
        this.createdAt = Objects.requireNonNull(builder.createdAt, "createdAt");
        this.requiresApproval = builder.requiresApproval;
        this.status = Objects.requireNonNull(builder.status, "status");
        this.channelRefundId = builder.channelRefundId;
        this.failureCode = builder.failureCode;
        this.finishedAt = builder.finishedAt;
        this.approvedBy = builder.approvedBy;
        this.approvedAt = builder.approvedAt;
        this.version = builder.version;
        if (status.isTerminal() && finishedAt == null) {
            throw new DomainException(ErrorCodes.REFUND_STATE_ILLEGAL, "终态退款单必须记录完成时间");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 双人复核通过（企划书 11.10：大额/非工作时间退款必须复核）。
     *
     * <p>硬约束：复核人不得是发起人，否则"双人复核"名存实亡。</p>
     *
     * @return 是否本次完成了复核（重复复核返回 false）
     */
    public boolean approve(String approverId, Instant at) {
        Objects.requireNonNull(approverId, "approverId");
        if (!requiresApproval) {
            throw new DomainException(ErrorCodes.REFUND_STATE_ILLEGAL, "该退款单不需要复核");
        }
        if (approvedBy != null) {
            return false;
        }
        if (approverId.equals(operatorId)) {
            throw new DomainException(ErrorCodes.FORBIDDEN, "复核人不得与发起人相同（双人复核要求）");
        }
        if (status != RefundStatus.CREATED) {
            throw new DomainException(ErrorCodes.REFUND_STATE_ILLEGAL, "仅在待提交状态可复核");
        }
        this.approvedBy = approverId;
        this.approvedAt = at;
        this.version++;
        return true;
    }

    /** 是否已完成复核、可以向渠道提交。 */
    public boolean canSubmitToChannel() {
        return status == RefundStatus.CREATED && (!requiresApproval || approvedBy != null);
    }

    /** 是否等待复核。 */
    public boolean awaitingApproval() {
        return status == RefundStatus.CREATED && requiresApproval && approvedBy == null;
    }

    /** 已请求渠道，标记为处理中。重复调用幂等。 */
    public Optional<RefundStatus> markProcessing() {
        if (status == RefundStatus.PROCESSING) {
            return Optional.empty();
        }
        if (status != RefundStatus.CREATED) {
            throw new DomainException(ErrorCodes.REFUND_STATE_ILLEGAL, "仅 CREATED 退款单可置为 PROCESSING");
        }
        this.status = RefundStatus.PROCESSING;
        this.version++;
        return Optional.of(RefundStatus.PROCESSING);
    }

    /** 渠道确认退款成功。重复回调幂等（同一渠道退款单号视为重复）。 */
    public Optional<RefundStatus> markSuccess(String channelRefundIdValue, Instant at) {
        String channelId = Objects.requireNonNull(channelRefundIdValue, "channelRefundId");
        if (status == RefundStatus.SUCCESS) {
            if (!channelId.equals(channelRefundId)) {
                throw new DomainException(ErrorCodes.REFUND_STATE_ILLEGAL,
                    "退款单已完成但渠道单号不一致: " + channelRefundId + " vs " + channelId);
            }
            return Optional.empty();
        }
        if (status == RefundStatus.FAILED) {
            // 渠道"先失败后成功"必须人工介入，不允许自动翻转（防止对账失真）
            throw new DomainException(ErrorCodes.REFUND_STATE_ILLEGAL, "已终结失败的退款单不能自动置为成功，需人工冲正");
        }
        this.status = RefundStatus.SUCCESS;
        this.channelRefundId = channelId;
        this.finishedAt = at;
        this.version++;
        return Optional.of(RefundStatus.SUCCESS);
    }

    /** 渠道确认退款终结失败。 */
    public Optional<RefundStatus> markFailed(String code, Instant at) {
        if (status == RefundStatus.FAILED) {
            return Optional.empty();
        }
        if (status == RefundStatus.SUCCESS) {
            throw new DomainException(ErrorCodes.REFUND_STATE_ILLEGAL, "已成功的退款单不能置为失败");
        }
        this.status = RefundStatus.FAILED;
        this.failureCode = code;
        this.finishedAt = at;
        this.version++;
        return Optional.of(RefundStatus.FAILED);
    }

    /** 回填主键（仅供仓储在 INSERT 成功后调用）。 */
    public void assignId(long value) {
        if (this.id != 0L) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "退款单主键已存在，禁止重复回填");
        }
        this.id = value;
    }

    public long id() {
        return id;
    }

    public String outRefundNo() {
        return outRefundNo;
    }

    public long paymentOrderId() {
        return paymentOrderId;
    }

    public String outTradeNo() {
        return outTradeNo;
    }

    public String tenantId() {
        return tenantId;
    }

    public Money amount() {
        return amount;
    }

    public String reason() {
        return reason;
    }

    public String operatorId() {
        return operatorId;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public RefundStatus status() {
        return status;
    }

    public String channelRefundId() {
        return channelRefundId;
    }

    public String failureCode() {
        return failureCode;
    }

    public Instant finishedAt() {
        return finishedAt;
    }

    public boolean requiresApproval() {
        return requiresApproval;
    }

    public String approvedBy() {
        return approvedBy;
    }

    public Instant approvedAt() {
        return approvedAt;
    }

    public int version() {
        return version;
    }

    public static final class Builder {

        private long id;
        private String outRefundNo;
        private long paymentOrderId;
        private String outTradeNo;
        private String tenantId;
        private Money amount;
        private String reason;
        private String operatorId;
        private Instant createdAt;
        private boolean requiresApproval;
        private String approvedBy;
        private Instant approvedAt;
        private RefundStatus status = RefundStatus.CREATED;
        private String channelRefundId;
        private String failureCode;
        private Instant finishedAt;
        private int version;

        private Builder() {
        }

        public Builder id(long value) {
            this.id = value;
            return this;
        }

        public Builder outRefundNo(String value) {
            this.outRefundNo = value;
            return this;
        }

        public Builder paymentOrderId(long value) {
            this.paymentOrderId = value;
            return this;
        }

        public Builder outTradeNo(String value) {
            this.outTradeNo = value;
            return this;
        }

        public Builder tenantId(String value) {
            this.tenantId = value;
            return this;
        }

        public Builder amount(Money value) {
            this.amount = value;
            return this;
        }

        public Builder reason(String value) {
            this.reason = value;
            return this;
        }

        public Builder operatorId(String value) {
            this.operatorId = value;
            return this;
        }

        public Builder createdAt(Instant value) {
            this.createdAt = value;
            return this;
        }

        public Builder requiresApproval(boolean value) {
            this.requiresApproval = value;
            return this;
        }

        public Builder approvedBy(String value) {
            this.approvedBy = value;
            return this;
        }

        public Builder approvedAt(Instant value) {
            this.approvedAt = value;
            return this;
        }

        public Builder status(RefundStatus value) {
            this.status = value;
            return this;
        }

        public Builder channelRefundId(String value) {
            this.channelRefundId = value;
            return this;
        }

        public Builder failureCode(String value) {
            this.failureCode = value;
            return this;
        }

        public Builder finishedAt(Instant value) {
            this.finishedAt = value;
            return this;
        }

        public Builder version(int value) {
            this.version = value;
            return this;
        }

        public RefundOrder build() {
            return new RefundOrder(this);
        }
    }
}
