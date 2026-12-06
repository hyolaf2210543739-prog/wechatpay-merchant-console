package io.github.wxmc.bootstrap.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 定时任务开关与时间表。
 *
 * <p>做成配置而不是硬编码：私有部署客户经常要求"对账改到凌晨 4 点跑"，
 * 这类调整不该需要改代码重新发版。</p>
 *
 * @param enabled        总开关（测试环境可关掉）
 * @param reconcileCron  日终对账 cron（默认 02:00，须早于 08:00 完成）
 * @param reportCron     报表预聚合 cron
 * @param auditChainCron 审计链校验 cron
 * @param certificateCron 证书退役 cron
 */
@ConfigurationProperties(prefix = "wxmc.jobs")
public record JobsProperties(
    Boolean enabled,
    String reconcileCron,
    String reportCron,
    String auditChainCron,
    String certificateCron
) {

    public JobsProperties {
        if (enabled == null) {
            enabled = Boolean.TRUE;
        }
        if (reconcileCron == null) {
            reconcileCron = "0 0 2 * * *";
        }
        if (reportCron == null) {
            reportCron = "0 30 7 * * *";
        }
        if (auditChainCron == null) {
            auditChainCron = "0 0 3 * * *";
        }
        if (certificateCron == null) {
            certificateCron = "0 15 * * * *";
        }
    }
}
