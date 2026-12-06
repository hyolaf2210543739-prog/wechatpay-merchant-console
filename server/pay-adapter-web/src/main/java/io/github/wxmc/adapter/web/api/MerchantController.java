package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.AuditContexts;
import io.github.wxmc.adapter.web.security.CurrentUser;
import io.github.wxmc.adapter.web.security.RequirePermission;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.dto.CreateMerchantCommand;
import io.github.wxmc.application.service.CertApplicationService;
import io.github.wxmc.application.service.MerchantApplicationService;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.merchant.MerchantCert;
import io.github.wxmc.domain.merchant.MerchantType;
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
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 商户接入与证书管理接口（P0 模块一）。
 */
@RestController
@RequestMapping("/api/v1/merchants")
public class MerchantController {

    private final MerchantApplicationService merchantService;
    private final CertApplicationService certService;

    public MerchantController(MerchantApplicationService merchantService, CertApplicationService certService) {
        this.merchantService = merchantService;
        this.certService = certService;
    }

    @GetMapping
    @RequirePermission(Permission.MERCHANT_READ)
    public ApiResponse<List<MerchantView>> list(@RequestParam(required = false) String status,
                                                @RequestParam(required = false) String keyword,
                                                @RequestParam(required = false, defaultValue = "100") int limit) {
        List<MerchantView> views = merchantService.list(CurrentUser.dataScope(), limit).stream()
            .filter(merchant -> status == null || status.isBlank() || merchant.status().name().equalsIgnoreCase(status))
            .filter(merchant -> keyword == null || keyword.isBlank()
                || merchant.name().contains(keyword) || merchant.merchantNo().contains(keyword))
            .map(MerchantView::of)
            .toList();
        return ApiResponse.ok(views, TraceIdFilter.currentTraceId());
    }

    @GetMapping("/{id}")
    @RequirePermission(Permission.MERCHANT_READ)
    public ApiResponse<MerchantView> detail(@PathVariable long id) {
        return ApiResponse.ok(MerchantView.of(merchantService.get(id, CurrentUser.dataScope())),
            TraceIdFilter.currentTraceId());
    }

    @PostMapping
    @RequirePermission(Permission.MERCHANT_MANAGE)
    public ApiResponse<MerchantView> create(@Valid @RequestBody CreateMerchantRequest request,
                                            HttpServletRequest http) {
        CreateMerchantCommand command = new CreateMerchantCommand(request.merchantNo(), request.merchantName(),
            request.merchantType(), request.parentMerchantId(), request.appId(), request.subAppId(),
            request.feeRateBp(), request.contactName());
        return ApiResponse.ok(MerchantView.of(merchantService.create(command, AuditContexts.of(http))),
            TraceIdFilter.currentTraceId());
    }

    @PatchMapping("/{id}")
    @RequirePermission(Permission.MERCHANT_MANAGE)
    public ApiResponse<MerchantView> update(@PathVariable long id, @RequestBody UpdateMerchantRequest request,
                                            HttpServletRequest http) {
        Merchant merchant = request.feeRateBp() != null
            ? merchantService.updateFeeRate(id, request.feeRateBp(), AuditContexts.of(http))
            : merchantService.get(id, CurrentUser.dataScope());
        return ApiResponse.ok(MerchantView.of(merchant), TraceIdFilter.currentTraceId());
    }

    @PostMapping("/{id}/enable")
    @RequirePermission(Permission.MERCHANT_MANAGE)
    public ApiResponse<MerchantView> enable(@PathVariable long id, HttpServletRequest http) {
        return ApiResponse.ok(MerchantView.of(merchantService.enable(id, AuditContexts.of(http))),
            TraceIdFilter.currentTraceId());
    }

    @PostMapping("/{id}/disable")
    @RequirePermission(Permission.MERCHANT_MANAGE)
    public ApiResponse<MerchantView> disable(@PathVariable long id, @Valid @RequestBody DisableRequest request,
                                             HttpServletRequest http) {
        return ApiResponse.ok(MerchantView.of(merchantService.disable(id, request.reason(), AuditContexts.of(http))),
            TraceIdFilter.currentTraceId());
    }

    @PostMapping("/{id}/sub-app-id")
    @RequirePermission(Permission.MERCHANT_MANAGE)
    public ApiResponse<MerchantView> bindSubAppId(@PathVariable long id, @Valid @RequestBody SubAppIdRequest request,
                                                  HttpServletRequest http) {
        return ApiResponse.ok(MerchantView.of(
            merchantService.bindSubAppId(id, request.subAppId(), AuditContexts.of(http))),
            TraceIdFilter.currentTraceId());
    }

    @GetMapping("/{id}/certs")
    @RequirePermission(Permission.MERCHANT_READ)
    public ApiResponse<List<CertView>> listCerts(@PathVariable long id,
                                                 @RequestParam(required = false, defaultValue = "false")
                                                 boolean includeRetired) {
        return ApiResponse.ok(certService.list(id, includeRetired, CurrentUser.dataScope()).stream()
            .map(CertView::of).toList(), TraceIdFilter.currentTraceId());
    }

    @PostMapping("/{id}/certs")
    @RequirePermission(Permission.CERT_MANAGE)
    public ApiResponse<CertView> importCert(@PathVariable long id, @Valid @RequestBody ImportCertRequest request,
                                            HttpServletRequest http) {
        MerchantCert cert = certService.importCert(id, request.serialNo(), request.privateKeyPem(),
            request.notBefore(), request.notAfter(), AuditContexts.of(http));
        return ApiResponse.ok(CertView.of(cert), TraceIdFilter.currentTraceId());
    }

    /**
     * 商户视图。
     */
    public record MerchantView(long id, String merchantNo, String merchantName, String merchantType, String status,
                               Long parentMerchantId, String appId, String subAppId, boolean subAppIdBound,
                               int feeRateBp, String feeRatePercent, String contactName, String disabledReason,
                               Instant createdAt, Instant updatedAt) {

        public static MerchantView of(Merchant merchant) {
            return new MerchantView(merchant.id(), merchant.merchantNo(), merchant.name(),
                merchant.type().name(), merchant.status().name(), merchant.parentMerchantId(), merchant.appId(),
                merchant.subAppId(), merchant.subAppIdBound(), merchant.feeRateBp(),
                merchant.feeRate().toPercentString(), merchant.contactName(), merchant.disabledReason(),
                merchant.createdAt(), merchant.updatedAt());
        }
    }

    /**
     * 证书视图（序列号与有效期，永不返回私钥）。
     */
    public record CertView(long id, String serialNo, String status, Instant notBefore, Instant notAfter,
                           Instant createdAt, Instant retiredAt) {

        public static CertView of(MerchantCert cert) {
            return new CertView(cert.id(), cert.serialNo(), cert.status().name(), cert.notBefore(),
                cert.notAfter(), cert.createdAt(), cert.retiredAt());
        }
    }

    /** 新增商户请求。 */
    public record CreateMerchantRequest(
        @NotBlank String merchantNo,
        @NotBlank String merchantName,
        @NotNull MerchantType merchantType,
        Long parentMerchantId,
        String appId,
        String subAppId,
        @Min(0) @Max(10_000) int feeRateBp,
        String contactName
    ) {
    }

    /** 修改商户请求（当前支持费率）。 */
    public record UpdateMerchantRequest(@Min(0) @Max(10_000) Integer feeRateBp, String contactName) {
    }

    /** 停用请求。 */
    public record DisableRequest(@NotBlank String reason) {
    }

    /** 绑定 sub_appid 请求。 */
    public record SubAppIdRequest(@NotBlank String subAppId) {
    }

    /** 导入证书请求（私钥走 HTTPS 传输，服务端立即信封加密）。 */
    public record ImportCertRequest(
        @NotBlank String serialNo,
        @NotBlank String privateKeyPem,
        @NotNull Instant notBefore,
        @NotNull Instant notAfter
    ) {
    }
}
