package io.github.wxmc.bootstrap.config;

import io.github.wxmc.application.port.MerchantCertRepository;
import io.github.wxmc.application.port.NotifyLogRepository;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.port.ReconcileRepository;
import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.domain.order.OrderStatus;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 业务指标（企划书 15.2 + 附录 C）。
 *
 * <p><b>指标名是契约</b>：{@code deploy/prometheus/rules/wxmc-alerts.yml} 里的告警直接引用这些名字，
 * 改名等于让告警静默失效——所以这里每个指标都注明它对应的告警规则。</p>
 *
 * <p>所有 Gauge 都是惰性求值：抓取时才查库，且查询都走索引 + 带 limit。
 * 唯一例外是审计链状态，它由每日校验任务写入快照（见 {@link AuditChainHealth}），
 * 因为"整链校验"的代价与抓取频率无关地放在抓取路径上是不可接受的。</p>
 */
@Configuration(proxyBeanMethods = false)
public class MetricsConfiguration {

    /** 支付成功率与回调失败率的统计窗口。 */
    private static final Duration RATE_WINDOW = Duration.ofMinutes(15);
    /** 悬挂订单阈值（企划书 附录 C：PAYING > 30min 且 > 10 笔 → P2）。 */
    private static final Duration STUCK_THRESHOLD = Duration.ofMinutes(30);
    /** 证书到期预警窗口。 */
    private static final Duration CERT_WINDOW = Duration.ofDays(30);
    private static final int SCAN_LIMIT = 1000;

    @Bean
    public MeterBinder businessMetrics(ReconcileRepository reconcileRepository,
                                       PaymentOrderRepository paymentOrderRepository,
                                       MerchantCertRepository merchantCertRepository,
                                       RefundOrderRepository refundOrderRepository,
                                       NotifyLogRepository notifyLogRepository,
                                       AuditChainHealth auditChainHealth) {
        return registry -> {
            // 附录 C「对账差异：差异笔数 > 0 → P2」
            gauge(registry, "wxmc_reconcile_diff_count", "未处理对账差异笔数（非零即告警）",
                () -> reconcileRepository.countOpenDiffs());

            // 附录 C「订单悬挂：PAYING > 30min 且 > 10 笔 → P2」
            gauge(registry, "wxmc_order_stuck_count", "PAYING 超 30 分钟未终态订单数",
                () -> paymentOrderRepository.findStuckPaying(
                    Instant.now().minus(STUCK_THRESHOLD), SCAN_LIMIT).size());

            // 附录 C「证书到期：剩余 30 天 → P2」
            gauge(registry, "wxmc_cert_expiring_count", "30 天内到期证书数量",
                () -> merchantCertRepository.findExpiringBefore(Instant.now().plus(CERT_WINDOW)).size());

            // 附录 C「支付成功率骤降：< 95% 持续 5min → P1」（单位：百分比 0~100）
            gauge(registry, "wxmc_pay_success_rate", "近 15 分钟支付成功率（%）",
                () -> successRate(paymentOrderRepository));

            // 附录 C「回调验签失败：失败率 > 1% → P1」（单位：百分比 0~100）
            gauge(registry, "wxmc_callback_fail_rate", "近 15 分钟回调处理失败率（%）",
                () -> callbackFailRate(notifyLogRepository));

            // 附录 C「回调积压」的落库视角（队列积压需 Redis 侧指标，二者互补）
            gauge(registry, "wxmc_callback_pending_count", "已落库但尚未处理成功的回调条数",
                () -> notifyLogRepository.findPending(Instant.now().minusSeconds(30), SCAN_LIMIT).size());

            // 附录 C「审计链断链 → P0」：由每日校验任务写入快照
            gauge(registry, "wxmc_audit_chain_broken", "审计链断链标志（1 = 断链，P0）",
                auditChainHealth::brokenFlag);

            // 待提交/待复核退款（附录 C 未单列，但属于"钱在途"的先行指标）
            gauge(registry, "wxmc_refund_pending_submit", "待提交或待复核退款单数量",
                () -> refundOrderRepository.findPendingSubmit(SCAN_LIMIT).size());
        };
    }

    /**
     * 成功率 = PAID /（PAID + PAY_FAILED），任一为 0 时返回 100（"无失败"不等于"失败"）。
     */
    private double successRate(PaymentOrderRepository orders) {
        Instant now = Instant.now();
        Instant from = now.minus(RATE_WINDOW);
        long paid = orders.countByStatus(OrderStatus.PAID, from, now);
        long failed = orders.countByStatus(OrderStatus.PAY_FAILED, from, now);
        long total = paid + failed;
        return total == 0L ? 100.0d : paid * 100.0d / total;
    }

    private double callbackFailRate(NotifyLogRepository notifyLogs) {
        Instant now = Instant.now();
        Instant from = now.minus(RATE_WINDOW);
        long failed = notifyLogs.countByResult("FAIL", from, now);
        long success = notifyLogs.countByResult("SUCCESS", from, now);
        long total = failed + success;
        return total == 0L ? 0.0d : failed * 100.0d / total;
    }

    private void gauge(MeterRegistry registry, String name, String description, Supplier<Number> supplier) {
        Gauge.builder(name, supplier, value -> value.get().doubleValue())
            .description(description)
            .register(registry);
    }
}
