package io.github.wxmc.application.dto;

import java.util.List;

/**
 * 可支付性预检结果（企划书 10.8 第 4 项：把错误前置）。
 *
 * <p>下单前先回答"这单能不能付"，比让用户点了支付再报错体验好得多，
 * 也避免了"付不了还占了一个 out_trade_no"的脏单。</p>
 */
public record PrecheckResult(boolean payable, List<String> reasons, long maxAmountCents) {

    public static PrecheckResult ok(long maxAmountCents) {
        return new PrecheckResult(true, List.of(), maxAmountCents);
    }

    public static PrecheckResult reject(List<String> reasons, long maxAmountCents) {
        return new PrecheckResult(false, List.copyOf(reasons), maxAmountCents);
    }
}
