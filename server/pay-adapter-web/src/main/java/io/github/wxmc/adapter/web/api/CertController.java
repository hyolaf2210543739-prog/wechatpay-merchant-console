package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.security.AuditContexts;
import io.github.wxmc.adapter.web.security.CurrentUser;
import io.github.wxmc.adapter.web.security.RequirePermission;
import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.port.PlatformCertPort;
import io.github.wxmc.application.service.CertApplicationService;
import io.github.wxmc.domain.rbac.Permission;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 证书运维接口：吊销商户证书、查看/刷新微信平台证书。
 *
 * <p>平台证书是验签的唯一依据，因此单独开只读入口 + 手动强刷，
 * 便于"某个凌晨开始全量验签失败"时第一时间核对 serial 与有效期（企划书 11.3）。</p>
 */
@RestController
@RequestMapping("/api/v1")
public class CertController {

    private final CertApplicationService certService;
    private final PlatformCertPort platformCerts;

    public CertController(CertApplicationService certService, PlatformCertPort platformCerts) {
        this.certService = certService;
        this.platformCerts = platformCerts;
    }

    @PostMapping("/certs/{certId}/revoke")
    @RequirePermission(Permission.CERT_MANAGE)
    public ApiResponse<Void> revoke(@PathVariable long certId, @Valid @RequestBody RevokeRequest request,
                                    HttpServletRequest http) {
        certService.revoke(certId, request.reason(), AuditContexts.of(http));
        return ApiResponse.ok(null, TraceIdFilter.currentTraceId());
    }

    @GetMapping("/platform-certs")
    @RequirePermission(Permission.CERT_MANAGE)
    public ApiResponse<List<PlatformCertPort.PlatformCertView>> listPlatformCerts() {
        return ApiResponse.ok(platformCerts.list(), TraceIdFilter.currentTraceId());
    }

    @PostMapping("/platform-certs/refresh")
    @RequirePermission(Permission.CERT_MANAGE)
    public ApiResponse<Integer> refreshPlatformCerts() {
        return ApiResponse.ok(platformCerts.refreshNow(), TraceIdFilter.currentTraceId());
    }

    /** 吊销请求。 */
    public record RevokeRequest(@NotBlank String reason) {
    }

    /** 当前主体的数据范围（前端据此控制商户选择器，仅用于展示，不用于授权）。 */
    public static boolean hasMerchantAccess(long merchantId) {
        return CurrentUser.dataScope().allowsMerchant(merchantId);
    }
}
