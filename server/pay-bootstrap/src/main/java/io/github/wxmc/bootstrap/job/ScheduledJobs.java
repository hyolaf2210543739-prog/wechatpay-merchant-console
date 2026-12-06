package io.github.wxmc.bootstrap.job;

import io.github.wxmc.application.service.MaintenanceApplicationService;
import io.github.wxmc.domain.audit.AuditHasher;
import java.time.LocalDate;
import java.time.ZoneId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 定时任务入口（企划书 13.4 四道闸的自动化部分 + 14.x 运维任务）。
 *
 * <p>每个任务都做了"有界处理"（一次只处理 N 条）与"独立异常隔离"，
 * 避免一个任务的失败把调度线程池拖死。</p>
 *
 * <p>注意：单机部署用 {@code @Scheduled} 足够；多实例部署必须换成分布式调度
 * （如 XXL-Job）或加分布式锁，否则对账会重复跑——重复跑本身是幂等的，
 * 但账单下载接口有频率限制，重复下载会触发渠道限流。</p>
 */
@Configuration(proxyBeanMethods = false)
public class ScheduledJobs {

    private static final Logger log = LoggerFactory.getLogger(ScheduledJobs.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private final MaintenanceApplicationService maintenance;

    public ScheduledJobs(MaintenanceApplicationService maintenance) {
        this.maintenance = maintenance;
    }

    /** 回调队列消费：1 秒一次，积压时靠扩容消费者而非拉长间隔。 */
    @Scheduled(fixedDelayString = "${wxmc.jobs.notify-consumer-delay-ms:1000}")
    public void consumeNotifyQueue() {
        guard("consumeNotifyQueue", () -> {
            int processed = maintenance.consumeNotifyQueue(200);
            if (processed > 0) {
                log.info("消费回调 {} 条", processed);
            }
        });
    }

    /** 主动查单补偿：PAYING 超 60 秒未终态即查（四道闸第三道）。 */
    @Scheduled(fixedDelayString = "${wxmc.jobs.query-compensation-delay-ms:60000}")
    public void queryStuckOrders() {
        guard("queryStuckOrders", () -> {
            int handled = maintenance.queryStuckOrders(100);
            if (handled > 0) {
                log.info("主动查单补偿 {} 笔", handled);
            }
        });
    }

    /** 超时关单：每 5 分钟一次。 */
    @Scheduled(fixedDelayString = "${wxmc.jobs.expire-close-delay-ms:300000}")
    public void closeExpiredOrders() {
        guard("closeExpiredOrders", () -> {
            int closed = maintenance.closeExpiredOrders(100);
            if (closed > 0) {
                log.info("超时关单 {} 笔", closed);
            }
        });
    }

    /** 退款补偿：补提交 + 在途查询。 */
    @Scheduled(fixedDelayString = "${wxmc.jobs.refund-retry-delay-ms:120000}")
    public void retryRefunds() {
        guard("retryRefunds", () -> {
            int handled = maintenance.retryRefunds(50);
            if (handled > 0) {
                log.info("退款补偿 {} 笔", handled);
            }
        });
    }

    /** 未处理回调补投。 */
    @Scheduled(fixedDelayString = "${wxmc.jobs.notify-requeue-delay-ms:300000}")
    public void requeueNotifications() {
        guard("requeueNotifications", () -> {
            int requeued = maintenance.requeuePendingNotifications(100);
            if (requeued > 0) {
                log.info("补投回调 {} 条", requeued);
            }
        });
    }

    /** 证书退役（新旧并存期结束）。 */
    @Scheduled(cron = "${wxmc.jobs.certificate-cron:0 15 * * * *}")
    public void retireCertificates() {
        guard("retireCertificates", () -> {
            int retired = maintenance.retireCertificates(50);
            if (retired > 0) {
                log.info("退役证书 {} 张", retired);
            }
        });
    }

    /** 日终对账（T+1，默认 02:00）。 */
    @Scheduled(cron = "${wxmc.jobs.reconcile-cron:0 0 2 * * *}")
    public void reconcileDaily() {
        guard("reconcileDaily", () -> {
            LocalDate yesterday = LocalDate.now(BUSINESS_ZONE).minusDays(1);
            var result = maintenance.reconcileDaily(yesterday);
            log.info("日终对账完成 date={} 成功={} 失败={} 差异={}", yesterday, result.batchesSucceeded(),
                result.batchesFailed(), result.diffCount());
        });
    }

    /** 报表预聚合（T+1，默认 07:30，须早于上班时间）。 */
    @Scheduled(cron = "${wxmc.jobs.report-cron:0 30 7 * * *}")
    public void aggregateReports() {
        guard("aggregateReports", () -> {
            LocalDate yesterday = LocalDate.now(BUSINESS_ZONE).minusDays(1);
            int rows = maintenance.aggregateReports(yesterday);
            log.info("报表预聚合完成 date={} 维度行={}", yesterday, rows);
        });
    }

    /** 审计链校验（默认 03:00）。断链是 P0。 */
    @Scheduled(cron = "${wxmc.jobs.audit-chain-cron:0 0 3 * * *}")
    public void verifyAuditChain() {
        guard("verifyAuditChain", () -> {
            LocalDate yesterday = LocalDate.now(BUSINESS_ZONE).minusDays(1);
            AuditHasher.ChainVerification verification = maintenance.verifyAuditChain(yesterday);
            if (!verification.valid()) {
                log.error("【P0】审计链校验失败 date={} reason={}", yesterday, verification.reason());
            } else {
                log.info("审计链校验通过 date={} 条数={}", yesterday, verification.checkedCount());
            }
        });
    }

    private void guard(String name, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            // 单个任务失败不得影响后续调度；异常进日志 + 指标由框架采集
            log.error("定时任务失败 job={}", name, ex);
        }
    }
}
