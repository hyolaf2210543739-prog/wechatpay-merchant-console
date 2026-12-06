package io.github.wxmc.domain.store;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 门店聚合（{@code store} 表）。
 *
 * <p>门店存在的理由不是"给商户分个类"，而是两个硬约束把它逼出来的：</p>
 * <ol>
 *   <li><b>数据权限的最小维度</b>：{@code sys_data_scope} 可以按门店授权
 *       （企划书 7.1），店长只看自己的店，商户管理员看全部门店；</li>
 *   <li><b>业绩归属的唯一维度</b>：13.7 规定"门店业绩按订单归属门店统计，跨店订单按预设规则
 *       唯一归属，不重复计"。要做到"唯一归属"，订单必须在下单那一刻就带上一个不可变的门店外键，
 *       而不是事后按商品/操作人猜。</li>
 * </ol>
 *
 * <p><b>为什么停用不校验"当前是否还有在途订单"</b>：门店停用是运营动作（关店、装修、换主体），
 * 不该被历史数据卡住；风险控制点在下单侧（{@link StoreStatus#canAcceptOrder()}）。
 * 这条边界写在这里，是为了避免以后有人在 {@code disable} 里加一句"还有未支付订单就拒绝停用"，
 * 把一个可恢复的动作变成不可执行的动作。</p>
 *
 * <p><b>为什么 {@code storeCode} 只在创建时校验一次</b>：它是业务侧对外的门店标识
 * （小程序里做多门店切换、对账单里按门店筛选都靠它），改了历史报表就再也对不上。
 * 因此这里没有 {@code changeCode} 方法——不是忘了写。</p>
 */
public final class Store {

    /** 门店编码：字母/数字/下划线/中划线，6~32 位（与 DDL 的 {@code VARCHAR(32)} 对齐）。 */
    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{6,32}$");

    /** 名称上限取自 DDL 的 {@code VARCHAR(64)}：领域先拦，避免落库时被截断成"另一个名字"。 */
    private static final int NAME_MAX_LENGTH = 64;

    private long id;
    private final String tenantId;
    private final long merchantId;
    private final String storeCode;
    private final Instant createdAt;

    private String storeName;
    private StoreStatus status;
    private Instant updatedAt;
    private int version;

    private Store(Builder builder) {
        this.id = builder.id;
        this.tenantId = builder.tenantId == null ? "0" : builder.tenantId;
        this.merchantId = requireMerchantId(builder.merchantId);
        this.storeCode = requireCode(builder.storeCode);
        this.storeName = requireName(builder.storeName);
        this.createdAt = Objects.requireNonNull(builder.createdAt, "createdAt");
        this.status = builder.status == null ? StoreStatus.ACTIVE : builder.status;
        this.updatedAt = builder.updatedAt == null ? builder.createdAt : builder.updatedAt;
        this.version = builder.version;
        if (version < 0) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "门店版本号不能为负数");
        }
    }

    /**
     * 新建门店（未落库，{@code id = 0}，{@code version = 0}，状态为 {@link StoreStatus#ACTIVE}）。
     *
     * <p>工厂方法而不是"builder + 自己记得填状态"：新店默认可用是业务规则，
     * 让调用方每次自己写 {@code status(ACTIVE)} 迟早在某处漏掉，然后出现"建完不能下单"的工单。</p>
     */
    public static Store create(long merchantId, String storeCode, String storeName, Instant at) {
        return builder()
            .merchantId(merchantId)
            .storeCode(storeCode)
            .storeName(storeName)
            .createdAt(at)
            .build();
    }

    public static Builder builder() {
        return new Builder();
    }

    private static long requireMerchantId(long value) {
        if (value <= 0) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "门店必须归属一个商户");
        }
        return value;
    }

    private static String requireCode(String value) {
        if (value == null || !CODE_PATTERN.matcher(value).matches()) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "门店编码必须是 6~32 位数字、字母、下划线或中划线");
        }
        return value;
    }

    private static String requireName(String value) {
        if (value == null || value.isBlank() || value.length() > NAME_MAX_LENGTH) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "门店名称必填且不超过 64 字");
        }
        return value;
    }

    /**
     * 改名。
     *
     * <p>同名视为幂等：不递增版本、不产生审计。否则前端"保存"按钮连点两下就会写出两条
     * "改了名字"的审计，而实际什么都没变——审计链的价值在于"每次变更都有记录"，
     * 而不是"每次点击都有记录"。</p>
     */
    public void rename(String newName, Instant at) {
        String validated = requireName(newName);
        if (validated.equals(storeName)) {
            return;
        }
        this.storeName = validated;
        touch(at);
    }

    /** 停用门店：幂等（已停用再停用不递增版本）。 */
    public void disable(Instant at) {
        if (status == StoreStatus.DISABLED) {
            return;
        }
        this.status = StoreStatus.DISABLED;
        touch(at);
    }

    /** 启用门店：幂等（已启用再启用不递增版本）。 */
    public void enable(Instant at) {
        if (status == StoreStatus.ACTIVE) {
            return;
        }
        this.status = StoreStatus.ACTIVE;
        touch(at);
    }

    /**
     * 回填落库后生成的主键。
     *
     * <p>插入前的聚合 {@code id} 是 0，而紧随其后的审计快照与 update 都需要真实主键。
     * 只允许"从 0 赋值一次"：允许改第二次就等于允许把一行数据指向另一行
     * （乐观锁也会因此对上别人的 version），这种串行数据在报表里几乎无法定位。</p>
     */
    public void assignId(long value) {
        if (value <= 0) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "门店主键必须为正数");
        }
        if (id != 0 && id != value) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "门店主键已赋值，不允许改写");
        }
        this.id = value;
    }

    private void touch(Instant at) {
        this.updatedAt = Objects.requireNonNull(at, "at");
        this.version++;
    }

    public long id() {
        return id;
    }

    public String tenantId() {
        return tenantId;
    }

    public long merchantId() {
        return merchantId;
    }

    public String storeCode() {
        return storeCode;
    }

    public String storeName() {
        return storeName;
    }

    public StoreStatus status() {
        return status;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    public int version() {
        return version;
    }

    /** 重建用 Builder（仓储按行映射时使用；业务代码请走 {@link #create}）。 */
    public static final class Builder {

        private long id;
        private String tenantId;
        private long merchantId;
        private String storeCode;
        private String storeName;
        private StoreStatus status = StoreStatus.ACTIVE;
        private Instant createdAt;
        private Instant updatedAt;
        private int version;

        private Builder() {
        }

        public Builder id(long value) {
            this.id = value;
            return this;
        }

        public Builder tenantId(String value) {
            this.tenantId = value;
            return this;
        }

        public Builder merchantId(long value) {
            this.merchantId = value;
            return this;
        }

        public Builder storeCode(String value) {
            this.storeCode = value;
            return this;
        }

        public Builder storeName(String value) {
            this.storeName = value;
            return this;
        }

        public Builder status(StoreStatus value) {
            this.status = value;
            return this;
        }

        public Builder createdAt(Instant value) {
            this.createdAt = value;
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

        public Store build() {
            return new Store(this);
        }
    }
}
