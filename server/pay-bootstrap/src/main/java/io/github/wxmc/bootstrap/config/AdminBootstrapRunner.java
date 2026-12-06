package io.github.wxmc.bootstrap.config;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.port.UserRepository;
import io.github.wxmc.application.service.UserAdminApplicationService;
import io.github.wxmc.domain.audit.AuditRecord;
import io.github.wxmc.domain.rbac.RoleCodes;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 首次启动初始化：创建内置管理员，并强制首登改密。
 *
 * <p>安全默认值：没有初始口令就<b>拒绝启动</b>，而不是生成随机口令写进日志
 * （日志会被收集、被转发、被截图，等于把口令公开）。
 * 私有部署场景下运维必须显式设置 {@code WXMC_ADMIN_INITIAL_PASSWORD}。</p>
 */
@Component
public class AdminBootstrapRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrapRunner.class);

    private final UserRepository users;
    private final UserAdminApplicationService userAdminService;
    private final String adminUsername;
    private final String initialPassword;
    private final boolean allowInsecureStart;

    public AdminBootstrapRunner(UserRepository users, UserAdminApplicationService userAdminService,
                                @Value("${wxmc.bootstrap.admin-username:admin}") String adminUsername,
                                @Value("${wxmc.bootstrap.admin-initial-password:}") String initialPassword,
                                @Value("${wxmc.bootstrap.allow-insecure-start:false}") boolean allowInsecureStart) {
        this.users = users;
        this.userAdminService = userAdminService;
        this.adminUsername = adminUsername;
        this.initialPassword = initialPassword;
        this.allowInsecureStart = allowInsecureStart;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (users.count() > 0L) {
            log.info("已存在用户，跳过初始化管理员创建");
            return;
        }
        if (initialPassword == null || initialPassword.isBlank()) {
            if (allowInsecureStart) {
                log.warn("未设置 WXMC_ADMIN_INITIAL_PASSWORD，且已显式允许不安全启动：系统暂无任何可用账号");
                return;
            }
            throw new IllegalStateException("""
                首次启动必须设置管理员初始口令：WXMC_ADMIN_INITIAL_PASSWORD（长度 ≥12 且含三类字符）。
                如仅用于本地演示，可设置 WXMC_BOOTSTRAP_ALLOW_INSECURE_START=true 跳过（不推荐）。
                """);
        }
        AuditContext context = new AuditContext("bootstrap", AuditRecord.ActorType.SYSTEM, "bootstrap",
            "127.0.0.1", "bootstrap");
        userAdminService.create(adminUsername, "系统管理员", initialPassword, List.of(RoleCodes.SUPER_ADMIN),
            context);
        log.warn("已创建初始管理员账号 {}：首次登录后必须修改口令并绑定 MFA（动态码）", adminUsername);
    }
}
