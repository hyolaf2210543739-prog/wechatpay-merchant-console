package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.AuditContexts;
import io.github.wxmc.adapter.web.security.CurrentUser;
import io.github.wxmc.adapter.web.security.RequirePermission;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.dto.RefundRequestCommand;
import io.github.wxmc.application.dto.RefundSearchQuery;
import io.github.wxmc.application.dto.RefundView;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.application.service.RefundApplicationService;
import io.github.wxmc.domain.rbac.Permission;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 退款接口。
 *
 * <p>权限拆分是关键：发起（REFUND_CREATE）与复核（REFUND_APPROVE）是两个独立权限点，
 * 这样"能发起不能复核"的角色划分才能落到代码里（企划书 11.10 双人复核）。</p>
 */
@RestController
@RequestMapping("/api/v1/refunds")
public class RefundController {

    private final RefundApplicationService refundService;

    public RefundController(RefundApplicationService refundService) {
        this.refundService = refundService;
    }

    @GetMapping
    @RequirePermission(Permission.ORDER_READ)
    public ApiResponse<PageBody<RefundView>> search(
        @RequestParam(required = false) Long merchantId,
        @RequestParam(required = false) List<String> status,
        @RequestParam(required = false) Instant from,
        @RequestParam(required = false) Instant to,
        @RequestParam(required = false) String outRefundNo,
        @RequestParam(required = false) String outTradeNo,
        @RequestParam(required = false) String cursor,
        @RequestParam(required = false, defaultValue = "20") int limit) {
        RefundSearchQuery query = new RefundSearchQuery(merchantId, status, from, to, outRefundNo, outTradeNo,
            cursor, limit);
        CursorPage<RefundView> page = refundService.search(query, CurrentUser.dataScope());
        return ApiResponse.ok(PageBody.of(page), TraceIdFilter.currentTraceId());
    }

    @PostMapping
    @RequirePermission(Permission.REFUND_CREATE)
    public ApiResponse<RefundView> request(@Valid @RequestBody CreateRefundRequest request,
                                           HttpServletRequest http) {
        RefundView view = refundService.request(new RefundRequestCommand(request.outTradeNo(),
            request.amountCents(), request.reason()), CurrentUser.dataScope(), AuditContexts.of(http));
        return ApiResponse.ok(view, TraceIdFilter.currentTraceId());
    }

    @PostMapping("/{outRefundNo}/approve")
    @RequirePermission(Permission.REFUND_APPROVE)
    public ApiResponse<RefundView> approve(@PathVariable String outRefundNo,
                                           @RequestBody(required = false) ApproveRequest request,
                                           HttpServletRequest http) {
        String note = request == null ? null : request.note();
        return ApiResponse.ok(refundService.approve(outRefundNo, note, CurrentUser.dataScope(),
            AuditContexts.of(http)), TraceIdFilter.currentTraceId());
    }

    @PostMapping("/{outRefundNo}/query")
    @RequirePermission(Permission.REFUND_CREATE)
    public ApiResponse<RefundView> query(@PathVariable String outRefundNo, HttpServletRequest http) {
        return ApiResponse.ok(refundService.queryChannel(outRefundNo, CurrentUser.dataScope(),
            AuditContexts.of(http)), TraceIdFilter.currentTraceId());
    }

    /** 发起退款请求。 */
    public record CreateRefundRequest(
        @NotBlank String outTradeNo,
        @NotNull @Min(1) @Max(100_000_000L) Long amountCents,
        String reason
    ) {
    }

    /** 复核请求。 */
    public record ApproveRequest(String note) {
    }
}
