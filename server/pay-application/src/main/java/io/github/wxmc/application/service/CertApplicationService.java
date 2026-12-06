package io.github.wxmc.application.service;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.port.MerchantCertRepository;
import io.github.wxmc.application.port.MerchantRepository;
import io.github.wxmc.application.port.SecretCipher;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.MerchantCert;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.security.SealedSecret;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 商户证书与密钥生命周期（P0 模块一 · 企划书 11.3）。
 *
 * <p>核心不变式：同一商户同一时刻只有一张 ACTIVE 证书用于签名，
 * 旧证书降级为 ROTATING 保留 24 小时用于验签存量报文，之后自动退役。
 * 少了这个并存期，某个凌晨的全量回调会突然验签失败。</p>
 */
public class CertApplicationService {

    /** 新旧并存期。 */
    public static final Duration ROTATING_GRACE = Duration.ofHours(24);

    private final MerchantCertRepository certs;
    private final MerchantRepository merchants;
    private final SecretCipher cipher;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final Clock clock;

    public CertApplicationService(MerchantCertRepository certs, MerchantRepository merchants, SecretCipher cipher,
                                  AuditService audit, TransactionTemplate tx, Clock clock) {
        this.certs = certs;
        this.merchants = merchants;
        this.cipher = cipher;
        this.audit = audit;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * 导入商户 API 证书（私钥立即信封加密，明文不落库、不落日志）。
     */
    public MerchantCert importCert(long merchantId, String serialNo, String privateKeyPem,
                                   Instant notBefore, Instant notAfter, AuditContext context) {
        Objects.requireNonNull(privateKeyPem, "privateKeyPem");
        if (!privateKeyPem.contains("BEGIN") || !privateKeyPem.contains("PRIVATE KEY")) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "私钥内容不是合法的 PEM 密钥文件");
        }
        Instant now = clock.instant();
        SealedSecret sealed = cipher.seal(privateKeyPem);
        return tx.execute(status -> {
            merchants.findById(merchantId)
                .orElseThrow(() -> new DomainException(ErrorCodes.MERCHANT_NOT_FOUND, "商户不存在"));
            // 先查重：让"重复导入同一张证书"得到明确 400，而不是唯一索引异常穿透成 500
            certs.listByMerchant(merchantId, true).stream()
                .filter(existingCert -> existingCert.serialNo().equals(serialNo))
                .findFirst()
                .ifPresent(existingCert -> {
                    throw new DomainException(ErrorCodes.PARAM_INVALID,
                        "证书序列号已存在：" + serialNo + "（如需更新请先吊销旧证书或使用新序列号）");
                });
            MerchantCert rotating = null;
            var existing = certs.findActiveByMerchant(merchantId);
            if (existing.isPresent()) {
                MerchantCert previous = existing.orElseThrow();
                previous.beginRotation();
                certs.update(previous);
                rotating = previous;
            }
            MerchantCert cert = MerchantCert.builder()
                .merchantId(merchantId)
                .serialNo(serialNo)
                .privateKeySecret(sealed)
                .notBefore(notBefore)
                .notAfter(notAfter)
                .createdAt(now)
                .status(MerchantCert.CertStatus.ACTIVE)
                .build();
            long certId = certs.insert(cert);
            cert = certs.findById(certId)
                .orElseThrow(() -> new DomainException(ErrorCodes.CERT_EXPIRED, "证书写入后回读失败"));
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("serialNo", serialNo);
            after.put("notBefore", notBefore.toString());
            after.put("notAfter", notAfter.toString());
            after.put("kekId", sealed.kekId());
            audit.success(context, AuditAction.CERT_IMPORT, "MERCHANT_CERT", serialNo, null, after);
            if (rotating != null) {
                audit.success(context, AuditAction.CERT_ROTATE, "MERCHANT_CERT", rotating.serialNo(),
                    Map.of("status", "ACTIVE"), Map.of("status", rotating.status().name()));
            }
            return cert;
        });
    }

    /**
     * 退役并存期已结束的证书（定时任务）。返回退役数量。
     */
    public int retireRotating(int limit) {
        Instant deadline = clock.instant().minus(ROTATING_GRACE);
        List<MerchantCert> candidates = certs.findRotatingBefore(deadline);
        int retired = 0;
        for (MerchantCert cert : candidates) {
            if (retired >= limit) {
                break;
            }
            tx.executeWithoutResult(status -> {
                cert.retire(clock.instant());
                certs.update(cert);
            });
            retired++;
        }
        return retired;
    }

    /** 到期提醒扫描：返回需要告警的证书（30/7/1 天分级）。 */
    public List<MerchantCert> expiringWithin(Duration window) {
        return certs.findExpiringBefore(clock.instant().plus(window));
    }

    /**
     * 吊销证书（销毁需要双人复核，这里只做状态变更 + 审计，复核由审批流程约束）。
     */
    public void revoke(long certId, String reason, AuditContext context) {
        tx.executeWithoutResult(status -> {
            MerchantCert cert = certs.findById(certId)
                .orElseThrow(() -> new DomainException(ErrorCodes.CERT_EXPIRED, "证书不存在"));
            cert.retire(clock.instant());
            certs.update(cert);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("status", cert.status().name());
            after.put("reason", reason);
            audit.success(context, AuditAction.CERT_REVOKE, "MERCHANT_CERT", cert.serialNo(),
                Map.of("status", "ACTIVE"), after);
        });
    }

    public List<MerchantCert> list(long merchantId, boolean includeRetired, DataScope scope) {
        scope.requireMerchantAccess(merchantId);
        return certs.listByMerchant(merchantId, includeRetired);
    }

    /** 证书是否可作为签名主证书（供启用商户前检查）。 */
    public boolean hasActiveCert(long merchantId) {
        return certs.findActiveByMerchant(merchantId).isPresent();
    }
}
