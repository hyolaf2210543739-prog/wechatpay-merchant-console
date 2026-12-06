package io.github.wxmc.domain.channel;

/**
 * 支付渠道抽象（企划书 16.2）。
 *
 * <p>业务层只依赖这个接口。新增支付宝/银联时，实现本接口即可，订单、退款、对账逻辑不动。</p>
 *
 * <p><b>实现约定</b>：</p>
 * <ul>
 *   <li>所有方法在渠道明确拒绝或网络失败时抛 {@link ChannelException}，
 *       并标注 {@code retryable}；</li>
 *   <li>查询类方法对"渠道无此单"应返回 {@code NOTPAY} 或抛可重试异常，不得返回 null；</li>
 *   <li>{@link #parseNotify} 必须完成验签 + 解密 + 标准化，任何失败都要中止处理。</li>
 * </ul>
 */
public interface PayChannel {

    ChannelType type();

    /** 下单，返回 prepay_id 或二维码链接。 */
    PrepayResult prepay(PrepayCommand command);

    /** 主动查单（四道闸第三道的数据来源）。 */
    ChannelOrderQuery query(String outTradeNo, ChannelContext context);

    /** 关单。已支付的单渠道会拒绝关闭，实现需如实抛不可重试异常。 */
    void close(CloseCommand command);

    /** 申请退款。 */
    ChannelRefundResult refund(RefundCommand command);

    /** 查询退款（异步退款收敛）。 */
    ChannelRefundResult queryRefund(String outRefundNo, ChannelContext context);

    /** 验签 + 解密 + 标准化回调事件。 */
    NotifyEvent parseNotify(RawNotify raw);

    /** 下载并解析 T+1 账单（交易/退款/资金）。 */
    ChannelBillFile downloadBill(BillQuery query);
}
