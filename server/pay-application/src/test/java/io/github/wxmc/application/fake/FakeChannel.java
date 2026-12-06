package io.github.wxmc.application.fake;

import io.github.wxmc.domain.channel.BillQuery;
import io.github.wxmc.domain.channel.ChannelBillFile;
import io.github.wxmc.domain.channel.ChannelContext;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.channel.ChannelOrderQuery;
import io.github.wxmc.domain.channel.ChannelRefundResult;
import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.CloseCommand;
import io.github.wxmc.domain.channel.NotifyEvent;
import io.github.wxmc.domain.channel.PayChannel;
import io.github.wxmc.domain.channel.PrepayCommand;
import io.github.wxmc.domain.channel.PrepayResult;
import io.github.wxmc.domain.channel.RawNotify;
import io.github.wxmc.domain.channel.RefundCommand;
import io.github.wxmc.domain.channel.RefundState;
import io.github.wxmc.domain.channel.TradeState;
import io.github.wxmc.domain.money.Money;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 可编排的假渠道：每一步都能注入"成功 / 可重试异常 / 不可重试异常 / 特定返回"。
 *
 * <p>所有调用都写进共享 {@link CallLog}，这样"先本地后渠道""先关渠道再关本地"
 * 这类顺序不变式才有可断言的证据（企划书 5.3、13.4）。</p>
 */
public final class FakeChannel implements PayChannel {

    private final CallLog log;

    public PrepayResult prepayResult = new PrepayResult("prepay-1", "weixin://wxpay/prepay-1",
        Instant.parse("2026-12-06T04:00:00Z"), "{}");
    public RuntimeException prepayError;
    public ChannelOrderQuery queryResult = new ChannelOrderQuery("wxmc-test", "4200000001",
        Money.ofCents(10000), Money.ofCents(10000), TradeState.NOTPAY, null, "{}");
    public RuntimeException queryError;
    public RuntimeException closeError;
    public ChannelRefundResult refundResult =
        new ChannelRefundResult("refund-channel-1", RefundState.SUCCESS, null, "{}");
    public RuntimeException refundError;
    public ChannelRefundResult queryRefundResult =
        new ChannelRefundResult("refund-channel-1", RefundState.PROCESSING, null, "{}");
    public NotifyEvent notifyEvent;
    public RuntimeException parseNotifyError;
    public ChannelBillFile billFile;
    public RuntimeException downloadBillError;

    public int prepayCalls;
    public int queryCalls;
    public int closeCalls;
    public int refundCalls;
    public int queryRefundCalls;
    public int parseNotifyCalls;
    public int downloadBillCalls;
    public final List<PrepayCommand> prepayCommands = new ArrayList<>();
    public final List<RefundCommand> refundCommands = new ArrayList<>();
    public final List<RawNotify> parsedNotifies = new ArrayList<>();

    public FakeChannel(CallLog log) {
        this.log = log;
    }

    /** 便捷构造：一次查询即"已支付"，金额与渠道单号可指定。 */
    public void respondPaid(Money amount, String transactionId) {
        this.queryResult = new ChannelOrderQuery("", transactionId, amount, amount, TradeState.SUCCESS,
            Instant.parse("2026-12-06T03:10:00Z"), "{}");
    }

    @Override
    public ChannelType type() {
        return ChannelType.WECHAT_PAY;
    }

    @Override
    public PrepayResult prepay(PrepayCommand command) {
        prepayCalls++;
        prepayCommands.add(command);
        log.record("channel.prepay");
        if (prepayError != null) {
            throw prepayError;
        }
        return prepayResult;
    }

    @Override
    public ChannelOrderQuery query(String outTradeNo, ChannelContext context) {
        queryCalls++;
        log.record("channel.query");
        if (queryError != null) {
            throw queryError;
        }
        return queryResult;
    }

    @Override
    public void close(CloseCommand command) {
        closeCalls++;
        log.record("channel.close");
        if (closeError != null) {
            throw closeError;
        }
    }

    @Override
    public ChannelRefundResult refund(RefundCommand command) {
        refundCalls++;
        refundCommands.add(command);
        log.record("channel.refund");
        if (refundError != null) {
            throw refundError;
        }
        return refundResult;
    }

    @Override
    public ChannelRefundResult queryRefund(String outRefundNo, ChannelContext context) {
        queryRefundCalls++;
        log.record("channel.queryRefund");
        return queryRefundResult;
    }

    @Override
    public NotifyEvent parseNotify(RawNotify raw) {
        parseNotifyCalls++;
        parsedNotifies.add(raw);
        log.record("channel.parseNotify");
        if (parseNotifyError != null) {
            throw parseNotifyError;
        }
        return notifyEvent;
    }

    @Override
    public ChannelBillFile downloadBill(BillQuery query) {
        downloadBillCalls++;
        log.record("channel.downloadBill");
        if (downloadBillError != null) {
            throw downloadBillError;
        }
        return billFile;
    }

    /** 便捷构造：可重试的渠道抖动（网络超时）。 */
    public static ChannelException retryableError() {
        return new ChannelException("渠道网络超时", "SYSTEM_ERROR", true);
    }

    /** 便捷构造：不可重试的渠道拒绝（参数错误）。 */
    public static ChannelException fatalError() {
        return new ChannelException("APPID_MCHID_NOT_MATCH", "PARAM_ERROR", false);
    }
}
