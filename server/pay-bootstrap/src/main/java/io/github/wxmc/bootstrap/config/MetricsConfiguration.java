package io.github.wxmc.bootstrap.config;

import io.github.wxmc.application.port.MerchantCertRepository;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.port.ReconcileRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;
import java.time.Instant;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 业务指标（企划书 15.2）。
 *
 * <p>资金系统最该被监控的不是 QPS，而是这四个"会直接影响钱"的数字：
 * 对账差异、悬挂订单、到期证书、待复核退款。它们直接进监控大盘，
 * 让告警规则（附录 C）不需要自己去写 SQL。</p>
 *
 * <p>注：Gauge 采用惰性求值，抓取时才查库；查询都走索引且带 limit，避免监控把数据库打挂。</p>
 */
@Configuration(proxyBeanMethods = false)
public class MetricsConfiguration {

    @Bean
    public MeterBinder businessMetrics(ReconcileRepository reconcileRepository,
                                       PaymentOrderRepository paymentOrderRepository,
                                       MerchantCertRepository merchantCertRepository,
                                       io.github.wxmc.application.port.RefundOrderRepository refundOrderRepository) {
        return registry -> {
            gauge(registry, "wxmc_reconcile_diff_open", "当日未处理对账差异笔数（非零即告警）",
                () -> reconcileRepository.countOpenDiffs());
            gauge(registry, "wxmc_order_stuck_paying", "PAYING 超 30 分钟未终态订单数",
                () -> paymentOrderRepository.findStuckPaying(Instant.now().minus(Duration.ofMinutes(30)), 1000)
                    .size());
            gauge(registry, "wxmc_cert_expiring_30d", "30 天内到期证书数量",
                () -> merchantCertRepository.findExpiringBefore(Instant.now().plus(Duration.ofDays(30))).size());
            gauge(registry, "wxmc_refund_pending_submit", "待提交/待复核退款单数量",
                () -> refundOrderRepository.findPendingSubmit(1000).size());
        };
    }

    private void gauge(MeterRegistry registry, String name, String description,
                       java.util.function.Supplier<Number> supplier) {
        Gauge.builder(name, supplier, value -> value.get().doubleValue())
            .description(description)
            .register(registry);
    }
}
