package io.github.wxmc.domain.merchant;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Rate;
import java.time.Instant;
import java.util.Objects;

/**
 * 商户主档聚合（{@code merchant} 表）。
 *
 * <p>激活前的强制检查项来自小程序的两次事故（企划书 10.1 ②、10.7）：
 * 没有证书就发不出请求；{@code sub_appid} 未绑定会得到不提示原因的
 * {@code APPID_MCHID_NOT_MATCH}。这两件事必须在"启用"这一刻拦住，
 * 而不是等到第一笔真实支付失败。</p>
 */
public final class Merchant {

    private final long id;
    private final String merchantNo;
    private final String name;
    private final MerchantType type;
    private final Long parentMerchantId;
    private final String appId;
    private final String tenantId;
    private final Instant createdAt;

    private MerchantStatus status;
    private String subAppId;
    private boolean subAppIdBound;
    private int feeRateBp;
    private String contactName;
    private String disabledReason;
    private Instant updatedAt;
    private int version;

    private Merchant(Builder builder) {
        this.id = builder.id;
        this.merchantNo = requireMerchantNo(builder.merchantNo);
        this.name = requireName(builder.name);
        this.type = Objects.requireNonNull(builder.type, "type");
        this.parentMerchantId = builder.parentMerchantId;
        this.appId = builder.appId;
        this.tenantId = builder.tenantId == null ? "0" : builder.tenantId;
        this.createdAt = Objects.requireNonNull(builder.createdAt, "createdAt");
        this.status = Objects.requireNonNull(builder.status, "status");
        this.subAppId = builder.subAppId;
        this.subAppIdBound = builder.subAppIdBound;
        this.feeRateBp = Rate.ofBasisPoints(builder.feeRateBp).basisPoints();
        this.contactName = builder.contactName;
        this.disabledReason = builder.disabledReason;
        this.updatedAt = builder.updatedAt == null ? builder.createdAt : builder.updatedAt;
        this.version = builder.version;
        if (type.requiresParent() && (parentMerchantId == null || parentMerchantId <= 0)) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "特约商户必须指定所属服务商");
        }
        if (status == MerchantStatus.ACTIVE && !subAppIdBindingSatisfied()) {
            throw new DomainException(ErrorCodes.MERCHANT_APPID_NOT_BOUND,
                "特约商户启用前必须绑定并授权 sub_appid");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    private static String requireMerchantNo(String value) {
        if (value == null || !value.matches("^[0-9A-Za-z]{6,32}$")) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "商户号必须是 6~32 位数字或字母");
        }
        return value;
    }

    private static String requireName(String value) {
        if (value == null || value.isBlank() || value.length() > 64) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "商户名称必填且不超过 64 字");
        }
        return value;
    }

    private boolean subAppIdBindingSatisfied() {
        return type != MerchantType.SUB_MERCHANT || (subAppId != null && subAppIdBound);
    }

    /**
     * 启用商户。强制校验：至少一张 ACTIVE 证书、特约商户已绑定 sub_appid。
     *
     * @param hasActiveCert 是否存在有效证书（由证书仓储判定）
     */
    public void activate(boolean hasActiveCert, Instant at) {
        if (status == MerchantStatus.ACTIVE) {
            return;
        }
        if (!hasActiveCert) {
            throw new DomainException(ErrorCodes.CERT_EXPIRED, "启用前必须导入有效的商户 API 证书");
        }
        if (!subAppIdBindingSatisfied()) {
            throw new DomainException(ErrorCodes.MERCHANT_APPID_NOT_BOUND,
                "特约商户启用前必须完成 sub_appid 授权绑定（否则下单会得到 APPID_MCHID_NOT_MATCH）");
        }
        this.status = MerchantStatus.ACTIVE;
        this.disabledReason = null;
        this.updatedAt = at;
        this.version++;
    }

    /** 停用：历史订单仍可查询与退款，但不再允许新下单。 */
    public void disable(String reason, Instant at) {
        if (status == MerchantStatus.DISABLED) {
            return;
        }
        this.status = MerchantStatus.DISABLED;
        this.disabledReason = reason;
        this.updatedAt = at;
        this.version++;
    }

    /** 标记证书/授权过期。 */
    public void markExpired(String reason, Instant at) {
        this.status = MerchantStatus.EXPIRED;
        this.disabledReason = reason;
        this.updatedAt = at;
        this.version++;
    }

    /** 绑定特约商户小程序 AppID（授权关系需在微信侧先行完成）。 */
    public void bindSubAppId(String value, Instant at) {
        if (type != MerchantType.SUB_MERCHANT) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "只有特约商户需要绑定 sub_appid");
        }
        if (value == null || !value.matches("^wx[0-9a-f]{16}$")) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "sub_appid 格式不合法");
        }
        this.subAppId = value;
        this.subAppIdBound = true;
        this.updatedAt = at;
        this.version++;
    }

    /** 调整费率（变更写审计）。 */
    public void updateFeeRate(Rate rate, Instant at) {
        Objects.requireNonNull(rate, "rate");
        this.feeRateBp = rate.basisPoints();
        this.updatedAt = at;
        this.version++;
    }

    public boolean canPrepay() {
        return status.canPrepay();
    }

    public long id() {
        return id;
    }

    public String merchantNo() {
        return merchantNo;
    }

    public String name() {
        return name;
    }

    public MerchantType type() {
        return type;
    }

    public Long parentMerchantId() {
        return parentMerchantId;
    }

    public String appId() {
        return appId;
    }

    public String tenantId() {
        return tenantId;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public MerchantStatus status() {
        return status;
    }

    public String subAppId() {
        return subAppId;
    }

    public boolean subAppIdBound() {
        return subAppIdBound;
    }

    public Rate feeRate() {
        return Rate.ofBasisPoints(feeRateBp);
    }

    public int feeRateBp() {
        return feeRateBp;
    }

    public String contactName() {
        return contactName;
    }

    public String disabledReason() {
        return disabledReason;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    public int version() {
        return version;
    }

    public static final class Builder {

        private long id;
        private String merchantNo;
        private String name;
        private MerchantType type = MerchantType.NORMAL;
        private Long parentMerchantId;
        private String appId;
        private String tenantId;
        private Instant createdAt;
        private MerchantStatus status = MerchantStatus.PENDING;
        private String subAppId;
        private boolean subAppIdBound;
        private int feeRateBp = 60;
        private String contactName;
        private String disabledReason;
        private Instant updatedAt;
        private int version;

        private Builder() {
        }

        public Builder id(long value) {
            this.id = value;
            return this;
        }

        public Builder merchantNo(String value) {
            this.merchantNo = value;
            return this;
        }

        public Builder name(String value) {
            this.name = value;
            return this;
        }

        public Builder type(MerchantType value) {
            this.type = value;
            return this;
        }

        public Builder parentMerchantId(Long value) {
            this.parentMerchantId = value;
            return this;
        }

        public Builder appId(String value) {
            this.appId = value;
            return this;
        }

        public Builder tenantId(String value) {
            this.tenantId = value;
            return this;
        }

        public Builder createdAt(Instant value) {
            this.createdAt = value;
            return this;
        }

        public Builder status(MerchantStatus value) {
            this.status = value;
            return this;
        }

        public Builder subAppId(String value) {
            this.subAppId = value;
            return this;
        }

        public Builder subAppIdBound(boolean value) {
            this.subAppIdBound = value;
            return this;
        }

        public Builder feeRateBp(int value) {
            this.feeRateBp = value;
            return this;
        }

        public Builder contactName(String value) {
            this.contactName = value;
            return this;
        }

        public Builder disabledReason(String value) {
            this.disabledReason = value;
            return this;
        }

        public Builder updatedAt(Instant value) {
            this.updatedAt = value;
            return this;
        }

        public Builder version(int value) {
            this.version = value;
            return this;
        }

        public Merchant build() {
            return new Merchant(this);
        }
    }
}
