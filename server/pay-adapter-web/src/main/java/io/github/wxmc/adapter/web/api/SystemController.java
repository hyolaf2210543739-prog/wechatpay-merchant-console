package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.RequirePermission;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.application.service.AuditService;
import io.github.wxmc.application.service.CertApplicationService;
import io.github.wxmc.application.service.ReconcileApplicationService;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.merchant.MerchantCert;
import io.github.wxmc.domain.rbac.Permission;
import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 系统健康与配置接口。
 *
 * <p>把"运维关心的四个数"直接放进管理后台首页：
 * 对账差异、悬挂订单、到期证书、审计链状态。
 * 让值班不必先打开 Grafana 才知道今天有没有资损风险（企划书 13.8 / 15.2）。</p>
 */
@RestController
@RequestMapping("/api/v1/system")
public class SystemController {

    private static final Logger log = LoggerFactory.getLogger(SystemController.class);

    private final DataSource dataSource;
    private final ObjectProvider<StringRedisTemplate> redisProvider;
    private final PaymentOrderRepository orders;
    private final ReconcileApplicationService reconcileService;
    private final CertApplicationService certService;
    private final AuditService auditService;
    private final String version;

    public SystemController(DataSource dataSource, ObjectProvider<StringRedisTemplate> redisProvider,
                            PaymentOrderRepository orders, ReconcileApplicationService reconcileService,
                            CertApplicationService certService, AuditService auditService,
                            @Value("${wxmc.version:0.1.0}") String version) {
        this.dataSource = dataSource;
        this.redisProvider = redisProvider;
        this.orders = orders;
        this.reconcileService = reconcileService;
        this.certService = certService;
        this.auditService = auditService;
        this.version = version;
    }

    @GetMapping("/health")
    @RequirePermission(Permission.CONFIG_MANAGE)
    public ApiResponse<HealthView> health() {
        DependencyStatus db = checkDatabase();
        DependencyStatus redis = checkRedis();
        long stuckOrders = orders.findStuckPaying(Instant.now().minus(Duration.ofMinutes(30)), 1000).size();
        List<CertAlert> certAlerts = certService.expiringWithin(Duration.ofDays(30)).stream()
            .map(CertAlert::of).toList();
        AuditHasher.ChainVerification chain = auditService.verifyChain(
            Instant.now().minus(Duration.ofDays(1)), Instant.now());
        HealthView view = new HealthView(version,
            TimeUnit.MILLISECONDS.toSeconds(ManagementFactory.getRuntimeMXBean().getUptime()),
            db, redis, reconcileService.openDiffCount(), stuckOrders, certAlerts,
            new ChainStatus(chain.valid(), chain.checkedCount(),
                chain.valid() ? null : chain.reason()));
        return ApiResponse.ok(view, TraceIdFilter.currentTraceId());
    }

    @GetMapping("/config")
    @RequirePermission(Permission.CONFIG_MANAGE)
    public ApiResponse<ConfigView> config() {
        return ApiResponse.ok(new ConfigView(version, "Asia/Shanghai", "CNY", 128,
            "订单金额单位=分；时间=ISO-8601 UTC 存储，展示按 Asia/Shanghai"), TraceIdFilter.currentTraceId());
    }

    private DependencyStatus checkDatabase() {
        long started = System.nanoTime();
        try (Connection connection = dataSource.getConnection()) {
            boolean valid = connection.isValid(2);
            long latency = (System.nanoTime() - started) / 1_000_000;
            return new DependencyStatus(valid ? "UP" : "DEGRADED", latency);
        } catch (Exception ex) {
            log.warn("数据库健康检查失败", ex);
            return new DependencyStatus("DOWN", -1);
        }
    }

    private DependencyStatus checkRedis() {
        StringRedisTemplate template = redisProvider.getIfAvailable();
        if (template == null) {
            // 单机部署允许不启用 Redis（内存兜底）；此时如实报告 UNUSED，而不是假装健康
            return new DependencyStatus("UNUSED", -1);
        }
        long started = System.nanoTime();
        try {
            template.hasKey("wxmc:health");
            long latency = (System.nanoTime() - started) / 1_000_000;
            return new DependencyStatus("UP", latency);
        } catch (Exception ex) {
            log.warn("Redis 健康检查失败", ex);
            return new DependencyStatus("DOWN", -1);
        }
    }

    /** 健康视图。 */
    public record HealthView(String version, long uptimeSeconds, DependencyStatus database,
                             DependencyStatus redis, long openDiffs, long stuckOrders,
                             List<CertAlert> certAlerts, ChainStatus auditChain) {
    }

    /** 依赖状态。 */
    public record DependencyStatus(String status, long latencyMs) {
    }

    /** 证书到期提醒。 */
    public record CertAlert(long merchantId, String serialNo, Instant notAfter, int level) {

        public static CertAlert of(MerchantCert cert) {
            return new CertAlert(cert.merchantId(), cert.serialNo(), cert.notAfter(),
                cert.expiryAlertLevel(Instant.now()));
        }
    }

    /** 审计链状态。 */
    public record ChainStatus(boolean valid, int checkedCount, String reason) {
    }

    /** 非敏感配置（供前端展示与排查）。 */
    public record ConfigView(String version, String timezone, String currency, int pageSizeLimit,
                             String conventions) {
    }
}
