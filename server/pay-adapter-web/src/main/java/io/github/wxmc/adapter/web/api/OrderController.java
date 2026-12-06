package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.AuditContexts;
import io.github.wxmc.adapter.web.security.CurrentUser;
import io.github.wxmc.adapter.web.security.RequirePermission;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.dto.CreateOrderCommand;
import io.github.wxmc.application.dto.OrderSearchQuery;
import io.github.wxmc.application.dto.OrderView;
import io.github.wxmc.application.dto.PrepayView;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.application.service.OrderApplicationService;
import io.github.wxmc.domain.channel.PayMethod;
import io.github.wxmc.domain.rbac.Permission;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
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
 * 订单接口。
 *
 * <p>所有查询接口都会把 {@link CurrentUser#dataScope()} 传给应用层——
 * 前端传的 merchantId 只是筛选条件，不是授权依据（企划书 11.6 A01）。</p>
 */
@RestController
@RequestMapping("/api/v1/orders")
public class OrderController {

    private final OrderApplicationService orderService;
    private final io.github.wxmc.application.port.NotifyUrlProvider notifyUrlProvider;

    public OrderController(OrderApplicationService orderService,
                           io.github.wxmc.application.port.NotifyUrlProvider notifyUrlProvider) {
        this.orderService = orderService;
        this.notifyUrlProvider = notifyUrlProvider;
    }

    @GetMapping
    @RequirePermission(Permission.ORDER_READ)
    public ApiResponse<PageBody<OrderView>> search(
        @RequestParam(required = false) Long merchantId,
        @RequestParam(required = false) Long storeId,
        @RequestParam(required = false) List<String> status,
        @RequestParam(required = false) Instant from,
        @RequestParam(required = false) Instant to,
        @RequestParam(required = false) String outTradeNo,
        @RequestParam(required = false) String transactionId,
        @RequestParam(required = false) String cursor,
        @RequestParam(required = false, defaultValue = "20") int limit) {
        OrderSearchQuery query = new OrderSearchQuery(merchantId, storeId, status, from, to, outTradeNo,
            transactionId, cursor, limit);
        CursorPage<OrderView> page = orderService.search(query, CurrentUser.dataScope());
        return ApiResponse.ok(PageBody.of(page), TraceIdFilter.currentTraceId());
    }

    @GetMapping("/{outTradeNo}")
    @RequirePermission(Permission.ORDER_READ)
    public ApiResponse<OrderView> detail(@PathVariable String outTradeNo) {
        return ApiResponse.ok(orderService.detail(outTradeNo, CurrentUser.dataScope()),
            TraceIdFilter.currentTraceId());
    }

    @PostMapping
    @RequirePermission(Permission.ORDER_MANUAL_FIX)
    public ApiResponse<PrepayView> create(@Valid @RequestBody CreateOrderRequest request,
                                          HttpServletRequest http) {
        // 回调地址只由服务端配置决定：前端传 notify_url 等于把"钱到账后通知谁"交给调用方（SSRF / 回调劫持）
        CreateOrderCommand command = new CreateOrderCommand(request.merchantId(), request.storeId(),
            request.appId(), request.subAppId(), request.amountCents(), request.payMethod(),
            request.description(), request.payerOpenId(), request.attach(),
            notifyUrlProvider.forMerchant(request.merchantId()));
        PrepayView view = orderService.createOrder(command, CurrentUser.dataScope(),
            AuditContexts.of(http));
        return ApiResponse.ok(view, TraceIdFilter.currentTraceId());
    }

    @PostMapping("/{outTradeNo}/reprepay")
    @RequirePermission(Permission.ORDER_MANUAL_FIX)
    public ApiResponse<PrepayView> reprepay(@PathVariable String outTradeNo, HttpServletRequest http) {
        return ApiResponse.ok(orderService.reprepay(outTradeNo, CurrentUser.dataScope(), AuditContexts.of(http)),
            TraceIdFilter.currentTraceId());
    }

    @PostMapping("/{outTradeNo}/query")
    @RequirePermission(Permission.ORDER_READ)
    public ApiResponse<OrderView> query(@PathVariable String outTradeNo, HttpServletRequest http) {
        return ApiResponse.ok(orderService.syncFromChannel(outTradeNo, CurrentUser.dataScope(),
            AuditContexts.of(http)), TraceIdFilter.currentTraceId());
    }

    @PostMapping("/{outTradeNo}/close")
    @RequirePermission(Permission.ORDER_MANUAL_FIX)
    public ApiResponse<OrderView> close(@PathVariable String outTradeNo,
                                        @Valid @RequestBody CloseOrderRequest request,
                                        HttpServletRequest http) {
        return ApiResponse.ok(orderService.close(outTradeNo, request.reason(), CurrentUser.dataScope(),
            AuditContexts.of(http)), TraceIdFilter.currentTraceId());
    }

    /**
     * 下单请求。金额以"分"传递，前端不做任何金额换算（企划书 11.9 前端不做安全判断）。
     */
    public record CreateOrderRequest(
        @NotNull Long merchantId,
        Long storeId,
        String appId,
        String subAppId,
        @NotNull @Min(1) @Max(100_000_000L) Long amountCents,
        @NotNull PayMethod payMethod,
        String description,
        String payerOpenId,
        String attach
    ) {
    }

    /** 关单请求。 */
    public record CloseOrderRequest(@NotNull String reason) {
    }
}
