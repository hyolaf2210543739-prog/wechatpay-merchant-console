package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.port.EventQueue;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.channel.ChannelOrderQuery;
import io.github.wxmc.domain.channel.PayChannel;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.rbac.DataScope;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 后台任务（对应企划书 13.4 第三道闸与 14.4 降级预案）。
 *
 * <p>所有任务都必须：可重入（跑两次不会重复记账）、有界（一次只处理 N 条）、
 * 失败可见（抛异常让调度器记录，而不是静默跳过）。</p>
 */
public class MaintenanceApplicationService {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceApplicationService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    /** PAYING 超过该时长仍未终态 → 主动查单（秒级核对的第一步）。 */
    private static final Duration STUCK_THRESHOLD = Duration.ofSeconds(60);
    /** 订单超时关单阈值。 */
    private static final Duration EXPIRE_THRESHOLD = Duration.ofHours(2);

    private final PaymentOrderRepository orders;
    private final MerchantApplicationService merchants;
    private final OrderApplicationService orderService;
    private final RefundApplicationService refundService;
    private final CertApplicationService certService;
    private final ReconcileApplicationService reconcileService;
    private final ReportApplicationService reportService;
    private final NotifyProcessingService notifyProcessing;
    private final CallbackApplicationService callbackService;
    private final AuditService audit;
    private final EventQueue queue;
    private final io.github.wxmc.application.port.ChannelRegistry channels;
    private final Clock clock;

    public MaintenanceApplicationService(PaymentOrderRepository orders, MerchantApplicationService merchants,
                                          OrderApplicationService orderService,
                                          RefundApplicationService refundService, CertApplicationService certService,
                                          ReconcileApplicationService reconcileService,
                                          ReportApplicationService reportService,
                                          NotifyProcessingService notifyProcessing,
                                          CallbackApplicationService callbackService, AuditService audit,
                                          EventQueue queue, io.github.wxmc.application.port.ChannelRegistry channels,
                                          Clock clock) {
        this.orders = orders;
        this.merchants = merchants;
        this.orderService = orderService;
        this.refundService = refundService;
        this.certService = certService;
        this.reconcileService = reconcileService;
        this.reportService = reportService;
        this.notifyProcessing = notifyProcessing;
        this.callbackService = callbackService;
        this.audit = audit;
        this.queue = queue;
        this.channels = channels;
        this.clock = clock;
    }

    /**
     * 消费回调队列（四道闸第 2 道的后半段）。
     */
    public int consumeNotifyQueue(int maxCount) {
        List<EventQueue.EventMessage> messages = queue.poll(CallbackApplicationService.TOPIC_NOTIFY,
            "wxmc-notify-consumer", maxCount, Duration.ofSeconds(60));
        int processed = 0;
        for (EventQueue.EventMessage message : messages) {
            try {
                long notifyLogId = Long.parseLong(message.payload());
                boolean done = notifyProcessing.process(notifyLogId);
                if (done) {
                    queue.ack(CallbackApplicationService.TOPIC_NOTIFY, "wxmc-notify-consumer", message.id());
                }
                processed++;
            } catch (RuntimeException ex) {
                log.error("回调队列消费失败 messageId={}", message.id(), ex);
            }
        }
        return processed;
    }

    /**
     * 主动查单补偿（四道闸第三道）。
     */
    public int queryStuckOrders(int limit) {
        AuditContext context = AuditContext.system("job-query-compensation");
        int handled = 0;
        for (PaymentOrder order : orders.findStuckPaying(clock.instant().minus(STUCK_THRESHOLD), limit)) {
            try {
                Merchant merchant = merchants.get(order.merchantId(), DataScope.all());
                PayChannel channel = channels.resolve(order.channel(), merchant.id(), order.appId(),
                    order.subAppId());
                ChannelOrderQuery query = channel.query(order.outTradeNo(), merchants.channelContext(merchant));
                orderService.applyQueryResult(order, query, OrderSource.QUERY, context);
                handled++;
            } catch (ChannelException ex) {
                log.warn("查单失败 outTradeNo={} retryable={} reason={}", order.outTradeNo(), ex.retryable(),
                    ex.getMessage());
            } catch (DomainException ex) {
                log.warn("查单补偿被状态机拒绝 outTradeNo={} code={} msg={}", order.outTradeNo(), ex.code(),
                    ex.getMessage());
            }
        }
        return handled;
    }

    /**
     * 超时关单。
     */
    public int closeExpiredOrders(int limit) {
        AuditContext context = AuditContext.system("job-expire-close");
        int closed = 0;
        for (PaymentOrder order : orders.findExpiredUnpaid(clock.instant().minus(EXPIRE_THRESHOLD), limit)) {
            if (!order.isExpired(clock.instant())) {
                continue;
            }
            try {
                orderService.close(order.outTradeNo(), "超时未支付", DataScope.all(), context);
                closed++;
            } catch (DomainException ex) {
                log.info("关单跳过 outTradeNo={} code={} msg={}", order.outTradeNo(), ex.code(), ex.getMessage());
            }
        }
        return closed;
    }

    /** 退款补偿：补提交 + 在途查询。 */
    public int retryRefunds(int limit) {
        return refundService.retryPending(limit);
    }

    /** 证书退役（并存期结束）。 */
    public int retireCertificates(int limit) {
        return certService.retireRotating(limit);
    }

    /** 未处理回调补投。 */
    public int requeuePendingNotifications(int limit) {
        return callbackService.requeuePending(limit);
    }

    /** 日终对账（T+1 08:00 前完成）。 */
    public io.github.wxmc.application.dto.ReconcileRunResult reconcileDaily(LocalDate billDate) {
        io.github.wxmc.application.dto.ReconcileRunResult result =
            reconcileService.runDaily(billDate, AuditContext.system("job-reconcile"));
        log.info("对账完成 date={} created={} success={} failed={} diffs={}", billDate, result.batchesCreated(),
            result.batchesSucceeded(), result.batchesFailed(), result.diffCount());
        return result;
    }

    /** 报表预聚合（T+1）。 */
    public int aggregateReports(LocalDate statDate) {
        return reportService.aggregateDaily(statDate);
    }

    /**
     * 审计链完整性校验（每日）。断链必须 P0 告警（企划书 13.5）。
     */
    public AuditHasher.ChainVerification verifyAuditChain(LocalDate day) {
        var from = day.atStartOfDay(BUSINESS_ZONE).toInstant();
        var to = from.plus(Duration.ofDays(1));
        AuditHasher.ChainVerification verification = audit.verifyChain(from, to);
        if (!verification.valid()) {
            log.error("审计链断裂（P0）: {}", verification.reason());
        }
        return verification;
    }

    /**
     * 一键执行"分钟级"任务，供调度器与手动运维调用。
     */
    public MaintenanceTick tick() {
        int consumed = consumeNotifyQueue(200);
        int queried = queryStuckOrders(100);
        int refundsRetried = retryRefunds(50);
        int requeued = requeuePendingNotifications(100);
        return new MaintenanceTick(consumed, queried, refundsRetried, requeued);
    }

    /** 分钟级任务结果。 */
    public record MaintenanceTick(int queueConsumed, int ordersQueried, int refundsRetried,
                                  int notificationsRequeued) {
    }
}
