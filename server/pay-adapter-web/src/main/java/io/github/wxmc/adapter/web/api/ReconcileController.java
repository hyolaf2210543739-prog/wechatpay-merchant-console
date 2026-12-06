package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.AuditContexts;
import io.github.wxmc.adapter.web.security.CurrentUser;
import io.github.wxmc.adapter.web.security.RequirePermission;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.BatchDetailView;
import io.github.wxmc.application.dto.ReconcileDiffView;
import io.github.wxmc.application.dto.ReconcileRunResult;
import io.github.wxmc.application.port.ReconcileRepository;
import io.github.wxmc.application.service.ReconcileApplicationService;
import io.github.wxmc.application.support.ReconcileDiffAction;
import io.github.wxmc.domain.rbac.Permission;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 对账接口：批次列表、差异工作台、处理留痕、报告下载。
 */
@RestController
@RequestMapping("/api/v1/reconcile")
public class ReconcileController {

    private final ReconcileApplicationService reconcileService;

    public ReconcileController(ReconcileApplicationService reconcileService) {
        this.reconcileService = reconcileService;
    }

    @GetMapping("/batches")
    @RequirePermission(Permission.RECONCILE_READ)
    public ApiResponse<List<BatchView>> batches(
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return ApiResponse.ok(reconcileService.listBatches(date, CurrentUser.dataScope()).stream()
            .map(BatchView::of).toList(), TraceIdFilter.currentTraceId());
    }

    @PostMapping("/run")
    @RequirePermission(Permission.RECONCILE_HANDLE)
    public ApiResponse<ReconcileRunResult> run(@Valid @RequestBody RunRequest request, HttpServletRequest http) {
        AuditContext context = AuditContexts.of(http);
        return ApiResponse.ok(reconcileService.runDaily(request.date(), context), TraceIdFilter.currentTraceId());
    }

    @GetMapping("/batches/{id}")
    @RequirePermission(Permission.RECONCILE_READ)
    public ApiResponse<BatchDetailView> batch(@PathVariable long id) {
        return ApiResponse.ok(reconcileService.batchDetail(id, CurrentUser.dataScope()),
            TraceIdFilter.currentTraceId());
    }

    @GetMapping("/batches/{id}/diffs")
    @RequirePermission(Permission.RECONCILE_READ)
    public ApiResponse<List<ReconcileDiffView>> diffs(
        @PathVariable long id,
        @RequestParam(required = false) String code,
        @RequestParam(required = false, defaultValue = "true") boolean onlyOpen) {
        return ApiResponse.ok(reconcileService.listDiffs(id, code, onlyOpen, CurrentUser.dataScope()),
            TraceIdFilter.currentTraceId());
    }

    @PostMapping("/batches/{batchId}/diffs/{diffId}/handle")
    @RequirePermission(Permission.RECONCILE_HANDLE)
    public ApiResponse<Void> handle(@PathVariable long batchId, @PathVariable long diffId,
                                    @Valid @RequestBody HandleRequest request, HttpServletRequest http) {
        reconcileService.handleDiff(batchId, diffId, request.action(), request.note(),
            CurrentUser.dataScope(), AuditContexts.of(http));
        return ApiResponse.ok(null, TraceIdFilter.currentTraceId());
    }

    /**
     * 批次报告下载（CSV，财务可直接进 Excel 复核）。
     */
    @GetMapping("/batches/{id}/report")
    @RequirePermission(Permission.RECONCILE_READ)
    public void report(@PathVariable long id,
                       @RequestParam(defaultValue = "csv") String format,
                       HttpServletResponse response) throws IOException {
        BatchDetailView detail = reconcileService.batchDetail(id, CurrentUser.dataScope());
        List<ReconcileDiffView> diffs = reconcileService.listDiffs(id, null, false, CurrentUser.dataScope());
        StringBuilder csv = new StringBuilder(1024);
        csv.append("批次号,商户ID,账单类型,账单日期,状态,总笔数,总金额(分),差异笔数,资损风险笔数\n");
        csv.append(detail.id()).append(',').append(detail.merchantId()).append(',').append(detail.billType())
            .append(',').append(detail.billDate()).append(',').append(detail.status()).append(',')
            .append(detail.totalCount()).append(',').append(detail.totalAmountCents()).append(',')
            .append(detail.diffTotal()).append(',').append(detail.assetLossRiskCount()).append('\n');
        csv.append('\n');
        csv.append("差异码,说明,商户单号,退款单号,渠道单号,本地金额(分),渠道金额(分),差额(分),状态,资损风险\n");
        for (ReconcileDiffView diff : diffs) {
            csv.append(diff.diffCode()).append(',')
                .append(escape(diff.diffCodeLabel())).append(',')
                .append(escape(diff.outTradeNo())).append(',')
                .append(escape(diff.outRefundNo())).append(',')
                .append(escape(diff.channelTxnId())).append(',')
                .append(diff.localAmountCents()).append(',')
                .append(diff.channelAmountCents()).append(',')
                .append(diff.amountGapCents()).append(',')
                .append(diff.status()).append(',')
                .append(diff.assetLossRisk() ? "是" : "否").append('\n');
        }
        // CSV 注入防护：以 = + - @ 开头的单元格前缀单引号
        byte[] payload = ("\uFEFF" + csv).getBytes(StandardCharsets.UTF_8);
        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"reconcile-" + id + ".csv\"");
        response.setContentLength(payload.length);
        response.getOutputStream().write(payload);
        response.flushBuffer();
    }

    private String escape(String value) {
        if (value == null) {
            return "";
        }
        String safe = value.replace("\"", "\"\"");
        if (safe.startsWith("=") || safe.startsWith("+") || safe.startsWith("-") || safe.startsWith("@")) {
            safe = "'" + safe;
        }
        return "\"" + safe + "\"";
    }

    /** 批次列表视图。 */
    public record BatchView(long id, long merchantId, String billType, String billDate, String status,
                            long totalCount, long totalAmountCents, String fileHash, String failureReason,
                            java.time.Instant createdAt, java.time.Instant finishedAt) {

        public static BatchView of(ReconcileRepository.ReconcileBatch batch) {
            return new BatchView(batch.id(), batch.merchantId(), batch.billType().name(),
                batch.billDate().toString(), batch.status(), batch.totalCount(), batch.totalAmountCents(),
                batch.fileHash(), batch.failureReason(), batch.createdAt(), batch.finishedAt());
        }
    }

    /** 触发对账请求。 */
    public record RunRequest(@NotNull @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
    }

    /** 差异处理请求。 */
    public record HandleRequest(@NotNull ReconcileDiffAction action, String note) {
    }

    /** 供前端展示可用的处理动作（含中文说明）。 */
    @GetMapping("/actions")
    @RequirePermission(Permission.RECONCILE_READ)
    public ApiResponse<List<ActionView>> actions() {
        return ApiResponse.ok(java.util.Arrays.stream(ReconcileDiffAction.values())
            .map(action -> new ActionView(action.name(), switch (action) {
                case REBUILD_ORDER -> "补录订单（长款）";
                case MARK_DUPLICATE -> "标记重复";
                case SYNC_STATUS -> "以渠道为准修正状态";
                case CLOSE_ORDER -> "查单确认后关单（短款 PHANTOM）";
                case RESEND_REFUND -> "重发退款（同一退款单号，渠道幂等）";
                case FREEZE -> "冻结待人工核查";
                case IGNORE -> "结案（需填写理由）";
            })).toList(), TraceIdFilter.currentTraceId());
    }

    /** 处理动作视图。 */
    public record ActionView(String code, String label) {
    }

    /** 用于编译期确认未使用的导入会被 checkstyle 拦住（保持显式依赖）。 */
    static final MediaType CSV = MediaType.parseMediaType("text/csv;charset=UTF-8");
}
