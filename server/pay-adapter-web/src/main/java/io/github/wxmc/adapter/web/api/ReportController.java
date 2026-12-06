package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.CurrentUser;
import io.github.wxmc.adapter.web.security.RequirePermission;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.dto.DashboardView;
import io.github.wxmc.application.service.ReportApplicationService;
import io.github.wxmc.domain.rbac.Permission;
import io.github.wxmc.domain.report.DailyAggregate;
import io.github.wxmc.domain.report.ReportMetrics;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 报表与看板接口。
 *
 * <p>金额一律返回"分"，派生指标（退款率、净入账）由服务端按唯一口径计算，
 * 前端只做展示（企划书 13.7）。</p>
 */
@RestController
@RequestMapping("/api/v1/reports")
public class ReportController {

    private final ReportApplicationService reportService;

    public ReportController(ReportApplicationService reportService) {
        this.reportService = reportService;
    }

    @GetMapping("/dashboard")
    @RequirePermission(Permission.REPORT_READ)
    public ApiResponse<DashboardView> dashboard() {
        return ApiResponse.ok(reportService.dashboard(CurrentUser.dataScope()), TraceIdFilter.currentTraceId());
    }

    @GetMapping("/daily")
    @RequirePermission(Permission.REPORT_READ)
    public ApiResponse<List<DailyRow>> daily(
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
        @RequestParam(required = false) Long merchantId,
        @RequestParam(required = false) Long storeId) {
        List<DailyAggregate> aggregates = reportService.dailyRange(from, to, merchantId, storeId,
            CurrentUser.dataScope());
        return ApiResponse.ok(aggregates.stream().map(DailyRow::of).toList(), TraceIdFilter.currentTraceId());
    }

    @GetMapping("/daily/export")
    @RequirePermission(Permission.DATA_EXPORT)
    public void export(
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
        @RequestParam(required = false) Long merchantId,
        @RequestParam(required = false) Long storeId,
        HttpServletResponse response) throws IOException {
        List<DailyAggregate> aggregates = reportService.dailyRange(from, to, merchantId, storeId,
            CurrentUser.dataScope());
        StringBuilder csv = new StringBuilder(2048);
        csv.append("日期,商户ID,门店ID,交易金额(分),退款金额(分),手续费(分),实收金额(分),净入账(分),订单数,退款笔数,退款率\n");
        for (DailyAggregate aggregate : aggregates) {
            ReportMetrics metrics = reportService.metricsOf(aggregate);
            csv.append(aggregate.statDate()).append(',')
                .append(aggregate.merchantId()).append(',')
                .append(aggregate.storeId() == null ? "" : aggregate.storeId()).append(',')
                .append(metrics.transactionAmount().cents()).append(',')
                .append(metrics.refundAmount().cents()).append(',')
                .append(metrics.feeAmount().cents()).append(',')
                .append(metrics.netReceivedAmount().cents()).append(',')
                .append(metrics.netSettlementAmount().cents()).append(',')
                .append(metrics.orderCount()).append(',')
                .append(metrics.refundCount()).append(',')
                .append(metrics.refundRate()).append('\n');
        }
        byte[] payload = ("\uFEFF" + csv).getBytes(StandardCharsets.UTF_8);
        response.setContentType("text/csv;charset=UTF-8");
        response.setHeader("Content-Disposition",
            "attachment; filename=\"report-" + from + "-" + to + ".csv\"");
        response.setContentLength(payload.length);
        response.getOutputStream().write(payload);
        response.flushBuffer();
    }

    /**
     * 日报行（含派生指标，与 CSV 导出同口径）。
     */
    public record DailyRow(String statDate, String merchantId, Long storeId, long transactionAmountCents,
                           long refundAmountCents, long feeAmountCents, long netReceivedAmountCents,
                           long netSettlementAmountCents, long orderCount, long refundCount, String refundRate) {

        public static DailyRow of(DailyAggregate aggregate) {
            ReportMetrics metrics = ReportMetrics.of(aggregate);
            return new DailyRow(aggregate.statDate(), aggregate.merchantId(), aggregate.storeId(),
                metrics.transactionAmount().cents(), metrics.refundAmount().cents(), metrics.feeAmount().cents(),
                metrics.netReceivedAmount().cents(), metrics.netSettlementAmount().cents(),
                metrics.orderCount(), metrics.refundCount(), metrics.refundRate().toString());
        }
    }
}
