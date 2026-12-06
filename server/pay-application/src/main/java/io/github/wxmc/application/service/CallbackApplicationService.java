package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.CallbackAck;
import io.github.wxmc.application.port.ChannelRegistry;
import io.github.wxmc.application.port.EventQueue;
import io.github.wxmc.application.port.MerchantCertRepository;
import io.github.wxmc.application.port.MerchantRepository;
import io.github.wxmc.application.port.NotifyLogRepository;
import io.github.wxmc.application.support.NotifyTask;
import io.github.wxmc.application.support.NotifyTaskCodec;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.channel.NotifyEvent;
import io.github.wxmc.domain.channel.PayChannel;
import io.github.wxmc.domain.channel.RawNotify;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.money.Money;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 回调网关的业务入口（企划书 5.3 第 1 条：回调先落库、立即返回 200，再异步处理）。
 *
 * <p>这条链路里刻意只做四件事：<b>限大小 → 验签解密 → 幂等落库 → 入队</b>。
 * 绝不在此查库、改单、发通知——微信的重试等待一旦被业务逻辑拖住，
 * 回调风暴会顺着线程池把整个应用拖垮。</p>
 */
public class CallbackApplicationService {

    /** 回调事件队列主题。 */
    public static final String TOPIC_NOTIFY = "wxmc:notify";

    private static final Logger LOG = LoggerFactory.getLogger(CallbackApplicationService.class);

    private final MerchantRepository merchants;
    private final MerchantCertRepository certs;
    private final ChannelRegistry channels;
    private final NotifyLogRepository notifyLogs;
    private final EventQueue queue;
    private final NotifyTaskCodec codec;
    private final Clock clock;

    public CallbackApplicationService(MerchantRepository merchants, MerchantCertRepository certs,
                                      ChannelRegistry channels, NotifyLogRepository notifyLogs,
                                      EventQueue queue, NotifyTaskCodec codec, Clock clock) {
        this.merchants = merchants;
        this.certs = certs;
        this.channels = channels;
        this.notifyLogs = notifyLogs;
        this.queue = queue;
        this.codec = codec;
        this.clock = clock;
    }

    /**
     * 接收一条回调。
     *
     * @param merchantId 回调 URL 中携带的商户标识（服务商模式下为子商户）
     */
    public CallbackAck ingest(long merchantId, Map<String, String> headers, byte[] body, String traceId) {
        Instant start = clock.instant();
        RawNotify raw = new RawNotify(merchantId, headers, body);
        if (!raw.withinSizeLimit()) {
            LOG.warn("回调报文超过大小限制 merchantId={} size={}", merchantId, body.length);
            return CallbackAck.fail("报文超过 64KB 限制");
        }
        Merchant merchant = merchants.findById(merchantId).orElse(null);
        if (merchant == null) {
            return CallbackAck.fail("未知商户");
        }
        if (certs.findActiveByMerchant(merchantId).isEmpty()) {
            // 我方配置缺失：不是报文的问题，回 503 让渠道重试比 401 更利于自愈
            return CallbackAck.temporaryUnavailable("商户证书未配置，无法验签");
        }
        PayChannel channel = channels.resolve(io.github.wxmc.domain.channel.ChannelType.WECHAT_PAY,
            merchantId, merchant.appId(), merchant.subAppId());

        NotifyEvent event;
        try {
            event = channel.parseNotify(raw);
        } catch (ChannelException ex) {
            // 验签失败即 401：这是最暴露的入口，任何"宽容处理"都会变成伪造资金通知的缺口
            notifyLogs.insertIfAbsent(new NotifyLogRepository.NotifyLogRecord(0, traceId, merchantId,
                "INVALID:" + traceId, "UNKNOWN", null, null, headers.get("Wechatpay-Signature"),
                new String(body, java.nio.charset.StandardCharsets.UTF_8), null, false, "FAIL", 0,
                clock.instant().toEpochMilli() - start.toEpochMilli(), start, null));
            LOG.warn("回调验签/解密失败 merchantId={} reason={}", merchantId, ex.getMessage());
            // 平台证书尚未刷新 / 拉取失败属于"我方暂时不可用"，给渠道一个可重试的信号
            boolean unavailable = String.valueOf(ex.channelCode()).contains("CERT")
                || String.valueOf(ex.channelCode()).contains("UNAVAILABLE")
                || String.valueOf(ex.getMessage()).contains("证书");
            return unavailable ? CallbackAck.temporaryUnavailable("平台证书暂不可用，请稍后重试")
                : CallbackAck.fail("验签或解密失败");
        }

        NotifyTask task = new NotifyTask(event.merchantId(), 0L, event.eventType(), event.resourceId(),
            event.outTradeNo(), event.transactionId(), event.outRefundNo(),
            event.tradeState() == null ? "UNKNOWN" : event.tradeState().name(),
            moneyOf(event.amount()), moneyOf(event.paidAmount()), moneyOf(event.refundAmount()),
            event.payerOpenId(), String.valueOf(event.occurredAt()),
            event.refundState() == null ? null : event.refundState().name());

        Optional<Long> logId = notifyLogs.insertIfAbsent(new NotifyLogRepository.NotifyLogRecord(0, traceId,
            merchantId, event.dedupKey(), event.eventType(), event.outTradeNo(), event.transactionId(),
            headers.get("Wechatpay-Signature"), new String(body, java.nio.charset.StandardCharsets.UTF_8),
            codec.encode(task, event.decryptedJson()), true, "PENDING", 0,
            clock.instant().toEpochMilli() - start.toEpochMilli(), start, null));
        if (logId.isEmpty()) {
            // 唯一键冲突 = 重复推送，直接 200，让微信停止重试
            return CallbackAck.duplicate();
        }
        long id = logId.orElseThrow();
        try {
            queue.publish(TOPIC_NOTIFY, String.valueOf(id));
        } catch (RuntimeException ex) {
            // 入队失败不影响应答：日志还在，pending 扫描任务会补投
            LOG.error("回调入队失败，等待补偿任务补投 logId={}", id, ex);
        }
        return CallbackAck.ok();
    }

    private long moneyOf(Money money) {
        return money == null ? 0L : money.cents();
    }

    /** 手工补投（运维接口）：把未处理的回调重新入队。 */
    public int requeuePending(int limit) {
        int count = 0;
        for (NotifyLogRepository.NotifyLogRecord record : notifyLogs.findPending(
            clock.instant().minusSeconds(30), limit)) {
            queue.publish(TOPIC_NOTIFY, String.valueOf(record.id()));
            count++;
        }
        return count;
    }

    /** 便于 web 层返回统一错误码。 */
    public static DomainException invalid(String message) {
        return new DomainException(io.github.wxmc.domain.common.ErrorCodes.PARAM_INVALID, message);
    }
}
