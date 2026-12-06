package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.MpAuthInterceptor;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.dto.MpLoginResult;
import io.github.wxmc.application.dto.MpPrepayResult;
import io.github.wxmc.application.dto.PrecheckResult;
import io.github.wxmc.application.port.MpSessionTokenPort;
import io.github.wxmc.application.service.MiniProgramApplicationService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 小程序端开放接口（企划书 10.8 的六个能力）。
 *
 * <p>与管理端完全隔离：路径在 {@code /api/v1/public/**}，用小程序专用令牌，
 * 不继承任何管理端权限。小程序端能做的事只有四件：
 * 登录、预检、下单、查自己的单。</p>
 */
@RestController
@RequestMapping("/api/v1/public")
public class MiniProgramController {

    private final MiniProgramApplicationService miniProgramService;
    private final List<TemplateView> templates;

    public MiniProgramController(MiniProgramApplicationService miniProgramService,
                                 @Value("${wxmc.miniprogram.templates:}") String templateConfig) {
        this.miniProgramService = miniProgramService;
        this.templates = parseTemplates(templateConfig);
    }

    /**
     * 能力 3：用户身份接口。入参 {@code code}，出参业务身份 + unionid。
     */
    @PostMapping("/auth/login")
    public ApiResponse<MpLoginResult> login(@Valid @RequestBody MpLoginRequest request) {
        return ApiResponse.ok(miniProgramService.login(request.appId(), request.code()),
            TraceIdFilter.currentTraceId());
    }

    /**
     * 能力 4：可支付性预检——下单前把错误前置。
     */
    @PostMapping("/orders/precheck")
    public ApiResponse<PrecheckResult> precheck(@Valid @RequestBody PrecheckRequest request) {
        return ApiResponse.ok(miniProgramService.precheck(request.merchantId(), request.storeId(),
            request.amountCents()), TraceIdFilter.currentTraceId());
    }

    /**
     * 能力 1：统一下单（后台按门店/商户自动路由到对应 sub_mchid）。
     */
    @PostMapping("/orders")
    public ApiResponse<MpPrepayResult> createOrder(@Valid @RequestBody MpOrderRequest request,
                                                    HttpServletRequest http) {
        MpSessionTokenPort.MpClaims claims = MpAuthInterceptor.current(http);
        return ApiResponse.ok(miniProgramService.createOrder(claims.appId(),
            new MiniProgramApplicationService.MpOrderCommand(request.merchantId(), request.storeId(),
                request.amountCents(), request.description(), request.attach()),
            new MiniProgramApplicationService.MpClaimsHolder(claims.mpUserId(), claims.appId(), claims.openid()),
            TraceIdFilter.currentTraceId(),
            io.github.wxmc.adapter.web.security.AuditContexts.clientIp(http)), TraceIdFilter.currentTraceId());
    }

    /**
     * 能力 2：支付结果查询（前端轮询，返回明确终态）。
     */
    @GetMapping("/orders/{outTradeNo}/status")
    public ApiResponse<MiniProgramApplicationService.OrderStatusView> status(@PathVariable String outTradeNo,
                                                                             HttpServletRequest http) {
        MpSessionTokenPort.MpClaims claims = MpAuthInterceptor.current(http);
        return ApiResponse.ok(miniProgramService.orderStatus(outTradeNo,
            new MiniProgramApplicationService.MpClaimsHolder(claims.mpUserId(), claims.appId(), claims.openid())),
            TraceIdFilter.currentTraceId());
    }

    /**
     * 能力 5：门店/商户列表，支撑多门店切换。
     */
    @GetMapping("/stores")
    public ApiResponse<List<MiniProgramApplicationService.StoreView>> stores(@RequestParam long merchantId) {
        return ApiResponse.ok(miniProgramService.stores(merchantId), TraceIdFilter.currentTraceId());
    }

    /**
     * 能力 6：订阅消息模板（模板 ID 由后台配置下发，避免每个小程序各配一套）。
     */
    @GetMapping("/subscribe-templates")
    public ApiResponse<List<TemplateView>> templates() {
        return ApiResponse.ok(templates, TraceIdFilter.currentTraceId());
    }

    /**
     * 模板配置格式：{@code key:templateId:标题,key2:templateId2:标题2}
     * （用环境变量注入，不落库，避免多环境模板 ID 混用）。
     */
    static List<TemplateView> parseTemplates(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(raw.split(","))
            .map(String::trim)
            .filter(item -> !item.isEmpty())
            .map(item -> {
                String[] parts = item.split(":", 3);
                return new TemplateView(parts[0], parts.length > 1 ? parts[1] : "",
                    parts.length > 2 ? parts[2] : parts[0]);
            })
            .toList();
    }

    /** 小程序登录请求。 */
    public record MpLoginRequest(@NotBlank String appId, @NotBlank String code) {
    }

    /** 预检请求。 */
    public record PrecheckRequest(@NotNull Long merchantId, Long storeId,
                                  @NotNull @Min(1) @Max(100_000_000L) Long amountCents) {
    }

    /** 下单请求（只允许商品与门店信息，不信任前端传来的商户归属之外的东西）。 */
    public record MpOrderRequest(
        @NotNull Long merchantId,
        Long storeId,
        @NotNull @Min(1) @Max(100_000_000L) Long amountCents,
        String description,
        String attach
    ) {
    }

    /** 订阅消息模板视图。 */
    public record TemplateView(String key, String templateId, String title) {
    }
}
