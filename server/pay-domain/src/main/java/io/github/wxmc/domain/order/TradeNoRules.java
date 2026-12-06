package io.github.wxmc.domain.order;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.util.regex.Pattern;

/**
 * 商户单号规则（{@code out_trade_no} / {@code out_refund_no}）。
 *
 * <p>微信侧限制：6~32 位，只能是数字、大小写字母、下划线、短横线与竖线。
 * 规则集中在这里，是因为这两个单号是幂等的锚点——格式一旦飘了，
 * 唯一索引拦不住"语义重复"的重复建单。</p>
 */
public final class TradeNoRules {

    private static final Pattern PATTERN = Pattern.compile("^[0-9A-Za-z_\\-|]{6,32}$");

    private TradeNoRules() {
    }

    public static String requireValid(String tradeNo, String fieldLabel) {
        if (tradeNo == null || tradeNo.length() < 6 || tradeNo.length() > 32
            || !PATTERN.matcher(tradeNo).matches()) {
            throw new DomainException(ErrorCodes.PARAM_INVALID,
                fieldLabel + " 必须是 6~32 位数字/字母/下划线/短横线/竖线");
        }
        return tradeNo;
    }
}
