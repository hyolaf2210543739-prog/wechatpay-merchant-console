package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.CurrentUser;
import io.github.wxmc.adapter.web.security.RequirePermission;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.port.AuditLogRepository;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.application.service.AuditService;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.audit.AuditRecord;
import io.github.wxmc.domain.rbac.Permission;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审计日志接口（只读）。
 *
 * <p>审计表应用账号无 UPDATE/DELETE 权限，因此这里天然只有查询能力，
 * 没有"删除审计"这类接口（企划书 13.5）。</p>
 */
@RestController
@RequestMapping("/api/v1/audit")
public class AuditController {

    private final AuditLogRepository auditLogs;
    private final AuditService auditService;

    public AuditController(AuditLogRepository auditLogs, AuditService auditService) {
        this.auditLogs = auditLogs;
        this.auditService = auditService;
    }

    @GetMapping
    @RequirePermission(Permission.AUDIT_READ)
    public ApiResponse<PageBody<AuditView>> search(
        @RequestParam(required = false) String actorId,
        @RequestParam(required = false) String action,
        @RequestParam(required = false) String resourceType,
        @RequestParam(required = false) Instant from,
        @RequestParam(required = false) Instant to,
        @RequestParam(required = false) String cursor,
        @RequestParam(required = false, defaultValue = "50") int limit) {
        AuditAction auditAction = action == null || action.isBlank() ? null
            : AuditAction.valueOf(action.toUpperCase(java.util.Locale.ROOT));
        CursorPage<AuditRecord> page = auditLogs.search(new AuditLogRepository.AuditQuery(actorId, auditAction,
            resourceType, null, from, to, cursor, Math.min(limit, 200)));
        return ApiResponse.ok(new PageBody<>(page.items().stream().map(AuditView::of).toList(),
            page.nextCursor()), TraceIdFilter.currentTraceId());
    }

    @GetMapping("/verify")
    @RequirePermission(Permission.AUDIT_READ)
    public ApiResponse<ChainView> verify(@RequestParam Instant from, @RequestParam Instant to) {
        AuditHasher.ChainVerification verification = auditService.verifyChain(from, to);
        return ApiResponse.ok(new ChainView(verification.valid(), verification.checkedCount(),
            verification.brokenIndex(), verification.reason()), TraceIdFilter.currentTraceId());
    }

    @GetMapping("/actions")
    @RequirePermission(Permission.AUDIT_READ)
    public ApiResponse<List<ActionView>> actions() {
        return ApiResponse.ok(java.util.Arrays.stream(AuditAction.values())
            .map(a -> new ActionView(a.name(), a.label())).toList(), TraceIdFilter.currentTraceId());
    }

    /** 审计视图。 */
    public record AuditView(long id, String traceId, String actorType, String actorId, String action,
                            String resourceType, String resourceId, String ip, String result,
                            Instant createdAt, String prevHash, String hash) {

        public static AuditView of(AuditRecord record) {
            return new AuditView(record.id(), record.traceId(), record.actorType().name(), record.actorId(),
                record.action().name(), record.resourceType(), record.resourceId(), record.ip(),
                record.result().name(), record.createdAt(), record.prevHash(), record.hash());
        }
    }

    /** 链校验结果。 */
    public record ChainView(boolean valid, int checkedCount, int brokenIndex, String reason) {
    }

    /** 动作视图。 */
    public record ActionView(String code, String label) {
    }

    /** 当前用户可用于前端展示（避免前端硬编码动作字典）。 */
    public static String currentActor() {
        return String.valueOf(CurrentUser.requirePrincipal().userId());
    }
}
