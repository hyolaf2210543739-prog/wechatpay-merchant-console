package io.github.wxmc.domain.merchant;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.security.SealedSecret;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * 商户 API 证书（含私钥密文）的元数据与生命周期（企划书 11.3）。
 *
 * <p>轮换规则：同一商户同一时刻只允许一张 {@link CertStatus#ACTIVE} 证书用于新请求，
 * 旧证书降级为 {@link CertStatus#ROTATING} 保留至多 24 小时用于验签存量报文，
 * 之后置为 {@link CertStatus#RETIRED}。这套状态机是"不做就会在某个凌晨全站验签失败"的那件事。</p>
 */
public final class MerchantCert {

    private final long id;
    private final long merchantId;
    private final String serialNo;
    private final SealedSecret privateKeySecret;
    private final Instant notBefore;
    private final Instant notAfter;
    private final Instant createdAt;

    private CertStatus status;
    private Instant retiredAt;

    private MerchantCert(Builder builder) {
        this.id = builder.id;
        this.merchantId = builder.merchantId;
        this.serialNo = Objects.requireNonNull(builder.serialNo, "serialNo");
        if (serialNo.isBlank() || serialNo.length() > 64) {
            throw new DomainException(ErrorCodes.CERT_EXPIRED, "证书序列号不合法");
        }
        this.privateKeySecret = Objects.requireNonNull(builder.privateKeySecret, "privateKeySecret");
        this.notBefore = Objects.requireNonNull(builder.notBefore, "notBefore");
        this.notAfter = Objects.requireNonNull(builder.notAfter, "notAfter");
        if (!notAfter.isAfter(notBefore)) {
            throw new DomainException(ErrorCodes.CERT_EXPIRED, "证书有效期不合法");
        }
        this.createdAt = Objects.requireNonNull(builder.createdAt, "createdAt");
        this.status = Objects.requireNonNull(builder.status, "status");
        this.retiredAt = builder.retiredAt;
    }

    public static Builder builder() {
        return new Builder();
    }

    public enum CertStatus {
        /** 当前用于新请求签名。 */
        ACTIVE,
        /** 新旧并存期，仅用于验签与幂等重放。 */
        ROTATING,
        /** 已过期或被微信侧吊销。 */
        EXPIRED,
        /** 已下线。 */
        RETIRED
    }

    public boolean isUsable(Instant now) {
        return (status == CertStatus.ACTIVE || status == CertStatus.ROTATING)
            && !now.isBefore(notBefore) && now.isBefore(notAfter);
    }

    public boolean isExpiringWithin(Instant now, Duration window) {
        return !notAfter.isAfter(now.plus(window));
    }

    /** 到期提醒分级：30 天 P2、7 天 P1、1 天 P0（附录 C）。 */
    public int expiryAlertLevel(Instant now) {
        Duration remaining = Duration.between(now, notAfter);
        if (remaining.isNegative()) {
            return 0;
        }
        if (remaining.toDays() >= 30) {
            return 0;
        }
        if (remaining.toDays() >= 7) {
            return 2;
        }
        if (remaining.toHours() >= 24) {
            return 1;
        }
        return 1;
    }

    /** 开始轮换：旧证书进入并存期。 */
    public void beginRotation() {
        if (status != CertStatus.ACTIVE) {
            throw new DomainException(ErrorCodes.CERT_ROTATE_FAILED, "只有 ACTIVE 证书可以进入轮换期");
        }
        this.status = CertStatus.ROTATING;
    }

    /** 并存期结束。 */
    public void retire(Instant at) {
        if (status == CertStatus.RETIRED) {
            return;
        }
        this.status = CertStatus.RETIRED;
        this.retiredAt = at;
    }

    public void expire() {
        this.status = CertStatus.EXPIRED;
    }

    public long id() {
        return id;
    }

    public long merchantId() {
        return merchantId;
    }

    public String serialNo() {
        return serialNo;
    }

    public SealedSecret privateKeySecret() {
        return privateKeySecret;
    }

    public Instant notBefore() {
        return notBefore;
    }

    public Instant notAfter() {
        return notAfter;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public CertStatus status() {
        return status;
    }

    public Instant retiredAt() {
        return retiredAt;
    }

    public static final class Builder {

        private long id;
        private long merchantId;
        private String serialNo;
        private SealedSecret privateKeySecret;
        private Instant notBefore;
        private Instant notAfter;
        private Instant createdAt;
        private CertStatus status = CertStatus.ACTIVE;
        private Instant retiredAt;

        private Builder() {
        }

        public Builder id(long value) {
            this.id = value;
            return this;
        }

        public Builder merchantId(long value) {
            this.merchantId = value;
            return this;
        }

        public Builder serialNo(String value) {
            this.serialNo = value;
            return this;
        }

        public Builder privateKeySecret(SealedSecret value) {
            this.privateKeySecret = value;
            return this;
        }

        public Builder notBefore(Instant value) {
            this.notBefore = value;
            return this;
        }

        public Builder notAfter(Instant value) {
            this.notAfter = value;
            return this;
        }

        public Builder createdAt(Instant value) {
            this.createdAt = value;
            return this;
        }

        public Builder status(CertStatus value) {
            this.status = value;
            return this;
        }

        public Builder retiredAt(Instant value) {
            this.retiredAt = value;
            return this;
        }

        public MerchantCert build() {
            return new MerchantCert(this);
        }
    }
}
