package io.github.wxmc.adapter.wechat.bill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.reconcile.BillRow;
import io.github.wxmc.domain.reconcile.BillSummary;
import io.github.wxmc.domain.reconcile.BillType;
import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 账单解析测试：每个用例都对应一种"真实账单的脏格式"。
 *
 * <p>覆盖面刻意按"出错会掉钱"排序：编码错、反引号没剥、金额用了浮点、
 * 汇总行没校验（文件被截断仍去对账 → 大批订单被误判短款）。</p>
 */
class BillCsvParserTest {

    private static final Charset GBK = Charset.forName("GBK");

    private static final String TRADE_BILL = """
        交易时间,公众账号ID,商户号,微信订单号,商户订单号,用户标识,交易状态,订单金额,退款金额,手续费
        `2026-12-05 10:00:00,`wx8888888888888888,`1900000109,`4200000001202612050001,`T20261205001,`oUpF8uMuAO,SUCCESS,`100.00,`0.00,`0.60
        2026-12-05 11:00:00,wx8888888888888888,1900000109,4200000001202612050002,T20261205002,oUpF8uMuAO,SUCCESS,1.50,0.00,0.01
        总交易单数,应结订单总金额,退款总金额,充值券退款总金额,手续费总金额
        `2,`101.50,`0.00,`0.00,`0.61
        """;

    private static final String REFUND_BILL = """
        trade_time,appid,mchid,transaction_id,out_trade_no,out_refund_no,refund_id,trade_state,refund_fee,total_fee
        2026-12-05 12:00:00,wx8888888888888888,1900000109,4200000001202612050001,T20261205001,R20261205001,50300000012026120500,SUCCESS,10.00,100.00
        total_transaction_count,settlement_total_amount,refund_total_amount,total_fee
        1,100.00,10.00,0.10
        """;

    private static final String FUND_BILL = """
        记账时间,微信支付业务单号,资金流水单号,业务名称,收支类型,收支金额,账户结余
        2026-12-05 10:00:00,4200000001202612050001,FF20261205001,交易,收入,`100.00,`1000.00
        2026-12-05 11:00:00,4200000001202612050002,FF20261205002,退款,支出,-10.50,`989.50
        总交易单数,订单总金额,退款总金额,手续费总金额
        2,89.50,10.50,0.00
        """;

    private final BillCsvParser parser = new BillCsvParser();

    @Test
    @DisplayName("UTF-8 BOM 账单：编码探测、反引号剥离、金额转分、行号、汇总一致性")
    void parses_utf8_bom_trade_bill() {
        byte[] content = ("\uFEFF" + TRADE_BILL).getBytes(StandardCharsets.UTF_8);

        ParsedBill parsed = parser.parse(content, BillType.TRADE);

        assertThat(parsed.charset()).isEqualTo(StandardCharsets.UTF_8);
        assertThat(parsed.rows()).hasSize(2);
        BillRow first = parsed.rows().get(0);
        assertThat(first.lineNo()).as("行号必须指向原始文件的第 2 行").isEqualTo(2);
        assertThat(first.billType()).isEqualTo(BillType.TRADE);
        assertThat(first.outTradeNo()).isEqualTo("T20261205001");
        assertThat(first.transactionId()).isEqualTo("4200000001202612050001");
        assertThat(first.amount().cents()).isEqualTo(10_000L);
        assertThat(first.refundAmount().isZero()).isTrue();
        assertThat(first.feeAmount().cents()).isEqualTo(60L);
        assertThat(first.tradeState()).isEqualTo("SUCCESS");
        assertThat(first.tradeTime()).isEqualTo("2026-12-05 10:00:00");
        assertThat(parsed.rows().get(1).lineNo()).isEqualTo(3);
        assertThat(parsed.rowCount()).isEqualTo(2);
        assertThat(parsed.aggregatedAmount().cents()).isEqualTo(10_150L);
        assertThat(parsed.summaryMatches()).isTrue();
        parsed.verifySummary();
    }

    @Test
    @DisplayName("GBK 账单：UTF-8 严格解码失败后回落到 GBK")
    void parses_gbk_trade_bill() {
        byte[] content = TRADE_BILL.getBytes(GBK);

        ParsedBill parsed = parser.parse(content, BillType.TRADE);

        assertThat(parsed.charset()).isEqualTo(GBK);
        assertThat(parsed.rows()).hasSize(2);
        assertThat(parsed.rows().get(0).outTradeNo()).isEqualTo("T20261205001");
        assertThat(parsed.summary().totalAmount().cents()).isEqualTo(10_150L);
        parsed.verifySummary();
    }

    @Test
    @DisplayName("英文表头退款账单：按商户退款单号为主键")
    void parses_english_refund_bill() {
        ParsedBill parsed = parser.parse(REFUND_BILL.getBytes(StandardCharsets.UTF_8), BillType.REFUND);

        BillRow row = parsed.rows().get(0);
        assertThat(row.billType()).isEqualTo(BillType.REFUND);
        assertThat(row.outRefundNo()).isEqualTo("R20261205001");
        assertThat(row.key()).isEqualTo("R20261205001");
        assertThat(row.amount().cents()).isEqualTo(10_000L);
        assertThat(row.refundAmount().cents()).isEqualTo(1_000L);
        parsed.verifySummary();
    }

    @Test
    @DisplayName("资金账单：支持负数收支金额（支出）")
    void parses_fund_flow_bill_with_negative_amounts() {
        ParsedBill parsed = parser.parse(FUND_BILL.getBytes(StandardCharsets.UTF_8), BillType.FUND);

        assertThat(parsed.rows()).hasSize(2);
        assertThat(parsed.rows().get(0).amount().cents()).isEqualTo(10_000L);
        assertThat(parsed.rows().get(1).amount().cents()).isEqualTo(-1_050L);
        assertThat(parsed.rows().get(0).transactionId()).isEqualTo("4200000001202612050001");
        assertThat(parsed.aggregatedAmount().cents()).isEqualTo(8_950L);
        parsed.verifySummary();
    }

    @Test
    @DisplayName("未知列被忽略（微信加列不会破坏解析）")
    void unknown_columns_are_ignored() {
        String withExtraColumn = TRADE_BILL.replace("手续费\n", "手续费,充值券退款金额\n")
            .replace("`0.60\n", "`0.60,`0.00\n")
            .replace("0.01\n", "0.01,0.00\n");

        ParsedBill parsed = parser.parse(withExtraColumn.getBytes(StandardCharsets.UTF_8), BillType.TRADE);

        assertThat(parsed.rows()).hasSize(2);
        assertThat(parsed.rows().get(0).amount().cents()).isEqualTo(10_000L);
        parsed.verifySummary();
    }

    @Test
    @DisplayName("引号包裹且含逗号的字段不会被切错列")
    void quoted_field_with_comma_does_not_shift_columns() {
        String content = """
            交易时间,商户订单号,微信订单号,商品名称,交易状态,订单金额
            2026-12-05 10:00:00,T001,4200000001,"套餐A,加料B",SUCCESS,100.00
            总交易单数,订单总金额,退款总金额
            1,100.00,0.00
            """;

        ParsedBill parsed = parser.parse(content.getBytes(StandardCharsets.UTF_8), BillType.TRADE);

        assertThat(parsed.rows().get(0).amount().cents()).isEqualTo(10_000L);
        assertThat(parsed.rows().get(0).outTradeNo()).isEqualTo("T001");
    }

    @Test
    @DisplayName("汇总笔数对不上：整批失败（文件被截断时必须重下）")
    void summary_count_mismatch_fails_batch() {
        String truncated = TRADE_BILL.replace("`2,`101.50", "`3,`101.50");

        ParsedBill parsed = parser.parse(truncated.getBytes(StandardCharsets.UTF_8), BillType.TRADE);

        assertThatThrownBy(parsed::verifySummary)
            .isInstanceOf(BillParseException.class)
            .hasMessageContaining("笔数不一致")
            .satisfies(ex -> assertThat(((BillParseException) ex).code())
                .isEqualTo(ErrorCodes.BILL_SUMMARY_MISMATCH));
    }

    @Test
    @DisplayName("汇总金额对不上：整批失败，并给出差额（元）")
    void summary_amount_mismatch_fails_batch() {
        String truncated = TRADE_BILL.replace("`2,`101.50", "`2,`101.49");

        ParsedBill parsed = parser.parse(truncated.getBytes(StandardCharsets.UTF_8), BillType.TRADE);

        assertThatThrownBy(parsed::verifySummary)
            .isInstanceOf(BillParseException.class)
            .hasMessageContaining("金额不一致")
            .hasMessageContaining("差额=0.01 元");
    }

    @Test
    @DisplayName("缺少汇总行：判为格式非法（不能拿不完整的账单去对账）")
    void missing_summary_is_rejected() {
        String noSummary = TRADE_BILL.substring(0, TRADE_BILL.indexOf("总交易单数"));

        assertThatThrownBy(() -> parser.parse(noSummary.getBytes(StandardCharsets.UTF_8), BillType.TRADE))
            .isInstanceOf(BillParseException.class)
            .hasMessageContaining("汇总行");
    }

    @Test
    @DisplayName("三位小数的金额被拒绝（禁止静默四舍五入）")
    void invalid_amount_is_rejected() {
        String badAmount = TRADE_BILL.replace("`100.00,`0.00,`0.60", "`100.005,`0.00,`0.60");

        assertThatThrownBy(() -> parser.parse(badAmount.getBytes(StandardCharsets.UTF_8), BillType.TRADE))
            .isInstanceOf(BillParseException.class)
            .hasMessageContaining("金额格式非法");
    }

    @Test
    @DisplayName("数据行没有单号：拒绝（否则对账无从定位）")
    void data_row_without_order_number_is_rejected() {
        String content = """
            交易时间,商户订单号,微信订单号,交易状态,订单金额
            2026-12-05 10:00:00,,,,100.00
            总交易单数,订单总金额,退款总金额
            1,100.00,0.00
            """;

        assertThatThrownBy(() -> parser.parse(content.getBytes(StandardCharsets.UTF_8), BillType.TRADE))
            .isInstanceOf(BillParseException.class)
            .hasMessageContaining("找不到任何单号");
    }

    @Test
    @DisplayName("无法识别的编码：直接失败（宽松解码会把乱码当成功）")
    void unrecognized_encoding_is_rejected() {
        byte[] garbage = {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};

        assertThatThrownBy(() -> parser.parse(garbage, BillType.TRADE))
            .isInstanceOf(BillParseException.class)
            .hasMessageContaining("编码无法识别");
    }

    @Test
    @DisplayName("gzip 压缩的账单内容可解析")
    void gzip_content_is_supported() throws Exception {
        byte[] gzipped = gzip(TRADE_BILL.getBytes(StandardCharsets.UTF_8));

        ParsedBill parsed = parser.parse(gzipped, BillType.TRADE);

        assertThat(parsed.rows()).hasSize(2);
        parsed.verifySummary();
    }

    @Test
    @DisplayName("金额转分：精确到分，负数与空值按约定处理")
    void amounts_are_converted_exactly() {
        assertThat(BillAmounts.parseYuanToCents("0.01").cents()).isEqualTo(1L);
        assertThat(BillAmounts.parseYuanToCents("1234.5").cents()).isEqualTo(123_450L);
        assertThat(BillAmounts.parseYuanToCents("1234.50").cents()).isEqualTo(123_450L);
        assertThat(BillAmounts.parseYuanToCents("-10.50").cents()).isEqualTo(-1_050L);
        assertThat(BillAmounts.parseYuanToCents("+10.50").cents()).isEqualTo(1_050L);
        assertThat(BillAmounts.parseYuanToCents("`100.00").cents()).isEqualTo(10_000L);
        assertThat(BillAmounts.parseYuanToCents("").cents()).isZero();
        assertThat(BillAmounts.parseCount("`1234")).isEqualTo(1_234L);
        assertThatThrownBy(() -> BillAmounts.parseYuanToCents("1e3"))
            .isInstanceOf(BillParseException.class);
        assertThatThrownBy(() -> BillAmounts.parseYuanToCents("￥100.00"))
            .isInstanceOf(BillParseException.class);
    }

    @Test
    @DisplayName("BillSummary 的差额计算以分为单位（用于告警文案）")
    void summary_gap_is_reported_in_cents() {
        BillSummary summary = new BillSummary(1, Money.ofCents(10_000), 0, Money.ZERO, Money.ofCents(60));

        assertThat(summary.matches(1, Money.ofCents(10_000))).isTrue();
        assertThat(summary.amountGap(Money.ofCents(9_999)).cents()).isEqualTo(-1L);
    }

    private static byte[] gzip(byte[] content) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(content);
        }
        return out.toByteArray();
    }
}
