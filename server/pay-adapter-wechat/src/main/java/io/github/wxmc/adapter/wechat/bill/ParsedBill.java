package io.github.wxmc.adapter.wechat.bill;

import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.reconcile.BillRow;
import io.github.wxmc.domain.reconcile.BillSummary;
import io.github.wxmc.domain.reconcile.BillType;
import java.nio.charset.Charset;
import java.util.List;

/**
 * 一张账单的解析结果（不再保留原始字符串）。
 *
 * <p>{@code aggregatedAmount} 是"与汇总行同一口径"的金额合计：
 * 交易账单的汇总行统计的是<b>应结订单总金额</b>，而每行的 {@code BillRow.amount} 是订单金额；
 * 两者在有代金券/优惠时本来就不相等。做完整性校验时必须"同一列相加再比"，
 * 否则每天都会误报"账单不一致"——这是对账任务最常见的假警报来源。</p>
 *
 * @param billType         账单类型
 * @param charset          探测到的编码（留痕：中文账单偶尔是 GBK，排查乱码时第一现场）
 * @param rows             解析出的数据行（行号保留原始文件行号）
 * @param summary          文件末尾汇总行
 * @param aggregatedAmount 与汇总口径一致的金额合计
 */
public record ParsedBill(
    BillType billType,
    Charset charset,
    List<BillRow> rows,
    BillSummary summary,
    Money aggregatedAmount
) {

    public ParsedBill {
        rows = List.copyOf(rows);
    }

    public int rowCount() {
        return rows.size();
    }

    /** 汇总行与解析结果是否一致（不做校验时可用于打点）。 */
    public boolean summaryMatches() {
        return summary != null && summary.matches(rows.size(), aggregatedAmount);
    }

    /**
     * 完整性校验：笔数与金额都必须对得上，否则整批失败重下（企划书 13.2 第 2 步）。
     *
     * @throws BillParseException {@link ErrorCodes#BILL_SUMMARY_MISMATCH}
     */
    public void verifySummary() {
        if (summary == null) {
            throw new BillParseException(ErrorCodes.BILL_FORMAT_INVALID, "账单缺少汇总行，无法做完整性校验");
        }
        if (summary.totalCount() != rows.size()) {
            throw new BillParseException(ErrorCodes.BILL_SUMMARY_MISMATCH,
                "账单笔数不一致：汇总行=" + summary.totalCount() + " 实际解析=" + rows.size());
        }
        if (!summary.totalAmount().equals(aggregatedAmount)) {
            Money gap = aggregatedAmount.minus(summary.totalAmount());
            throw new BillParseException(ErrorCodes.BILL_SUMMARY_MISMATCH,
                "账单金额不一致：汇总行=" + summary.totalAmount().toYuanString()
                    + " 元 实际解析=" + aggregatedAmount.toYuanString() + " 元 差额=" + gap.toYuanString() + " 元");
        }
    }
}
