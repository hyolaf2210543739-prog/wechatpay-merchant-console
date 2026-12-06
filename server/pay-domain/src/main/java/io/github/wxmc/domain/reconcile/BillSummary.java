package io.github.wxmc.domain.reconcile;

import io.github.wxmc.domain.money.Money;

/**
 * 账单文件末尾的汇总行，用于完整性校验（企划书 13.2 第 2 步）。
 *
 * <p>先把"文件自身说有多少笔、多少钱"和"解析出多少笔、多少钱"对上，
 * 再去和本地库比。顺序反了就会出现"用被截断的账单去对账，把一堆订单误判为短款"。</p>
 */
public record BillSummary(
    long totalCount,
    Money totalAmount,
    long refundCount,
    Money refundAmount,
    Money totalFee
) {

    /**
     * 汇总行字段必须完整。
     *
     * <p>缺任何一个金额字段都意味着"这份账单无法用于校验完整性"，
     * 与其让调用方在别处 NPE，不如在构造时就明确失败（fail-fast）。</p>
     */
    public BillSummary {
        if (totalCount < 0 || refundCount < 0) {
            throw new io.github.wxmc.domain.common.DomainException(
                io.github.wxmc.domain.common.ErrorCodes.BILL_FORMAT_INVALID, "账单汇总笔数不能为负");
        }
        java.util.Objects.requireNonNull(totalAmount, "totalAmount");
        java.util.Objects.requireNonNull(refundAmount, "refundAmount");
        java.util.Objects.requireNonNull(totalFee, "totalFee");
    }

    /** 解析结果与汇总行是否一致。 */
    public boolean matches(long parsedCount, Money parsedAmount) {
        return totalCount == parsedCount && totalAmount.equals(parsedAmount);
    }

    /** 差额（用于告警文案，单位分）。 */
    public Money amountGap(Money parsedAmount) {
        return parsedAmount.minus(totalAmount);
    }
}
