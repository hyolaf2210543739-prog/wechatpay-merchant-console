package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.MerchantCert;
import io.github.wxmc.domain.rbac.DataScope;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 商户证书与密钥生命周期（企划书 11.3）。
 *
 * <p>不变式：同一商户同一时刻只有一张 ACTIVE 用于签名，旧证书降级 ROTATING 保留 24h 验签存量报文。
 * 少了这个并存期，某个凌晨的全量回调会集体验签失败。</p>
 */
class CertApplicationServiceTest {

    private static final long MERCHANT_ID = 88L;
    private static final String PEM = "-----BEGIN PRIVATE KEY-----\nMIIB\n-----END PRIVATE KEY-----";
    private static final AuditContext CONTEXT = AuditContext.system("trace-cert");

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.merchants.seed(AppFixture.activeMerchant(MERCHANT_ID));
    }

    @Test
    @DisplayName("导入证书：私钥必须信封加密落库（明文既不落库也不落日志）")
    void importSealsPrivateKey() {
        MerchantCert cert = fixture.certService.importCert(MERCHANT_ID, "SERIAL-NEW", PEM,
            AppFixture.DEFAULT_NOW, AppFixture.DEFAULT_NOW.plus(Duration.ofDays(365)), CONTEXT);

        assertThat(cert.status()).isEqualTo(MerchantCert.CertStatus.ACTIVE);
        assertThat(cert.privateKeySecret().cipherText()).startsWith("sealed::");
        assertThat(cert.privateKeySecret().cipherText()).as("密文里不能出现 PEM 头").doesNotStartWith("-----BEGIN");
        assertThat(cert.privateKeySecret().kekId()).isEqualTo("kek-test-1");
        assertThat(fixture.cipher.open(cert.privateKeySecret())).isEqualTo(PEM);
        assertThat(fixture.certService.hasActiveCert(MERCHANT_ID)).isTrue();
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.CERT_IMPORT
                && record.afterJson() != null && record.afterJson().contains("kekId"));
    }

    @Test
    @DisplayName("导入证书：非法 PEM 与不存在的商户都要被拒（不能把垃圾塞进签名链路）")
    void importRejectsInvalidInput() {
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.certService.importCert(MERCHANT_ID,
            "SERIAL-BAD", "not-a-pem", AppFixture.DEFAULT_NOW, AppFixture.DEFAULT_NOW.plusSeconds(100), CONTEXT));
        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND, () -> fixture.certService.importCert(404L,
            "SERIAL-404", PEM, AppFixture.DEFAULT_NOW, AppFixture.DEFAULT_NOW.plusSeconds(100), CONTEXT));
    }

    @Test
    @DisplayName("轮换：新证书 ACTIVE，旧证书降级 ROTATING（并存 24h 验签存量报文）并记 CERT_ROTATE")
    void importRotatesPreviousActiveCert() {
        fixture.certService.importCert(MERCHANT_ID, "SERIAL-1", PEM,
            AppFixture.DEFAULT_NOW, AppFixture.DEFAULT_NOW.plus(Duration.ofDays(365)), CONTEXT);
        long firstId = fixture.certs.lastInsertedId();

        fixture.certService.importCert(MERCHANT_ID, "SERIAL-2", PEM, AppFixture.DEFAULT_NOW,
            AppFixture.DEFAULT_NOW.plus(Duration.ofDays(365)), CONTEXT);

        assertThat(fixture.certs.findById(firstId).orElseThrow().status())
            .isEqualTo(MerchantCert.CertStatus.ROTATING);
        assertThat(fixture.certService.hasActiveCert(MERCHANT_ID)).isTrue();
        assertThat(fixture.certs.findActiveByMerchant(MERCHANT_ID).orElseThrow().serialNo())
            .isEqualTo("SERIAL-2");
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.CERT_ROTATE);
    }

    @Test
    @DisplayName("退役：只有并存期（24h）已结束的 ROTATING 证书才被退役，且受 limit 约束")
    void retireRotatingRespectsGracePeriodAndLimit() {
        fixture.certService.importCert(MERCHANT_ID, "SERIAL-A", PEM, AppFixture.DEFAULT_NOW,
            AppFixture.DEFAULT_NOW.plus(Duration.ofDays(365)), CONTEXT);
        fixture.certService.importCert(MERCHANT_ID, "SERIAL-B", PEM, AppFixture.DEFAULT_NOW,
            AppFixture.DEFAULT_NOW.plus(Duration.ofDays(365)), CONTEXT);
        fixture.certService.importCert(MERCHANT_ID, "SERIAL-C", PEM, AppFixture.DEFAULT_NOW,
            AppFixture.DEFAULT_NOW.plus(Duration.ofDays(365)), CONTEXT);

        assertThat(fixture.certService.retireRotating(10)).as("刚进入并存期不能退役").isZero();

        fixture.clock.advance(Duration.ofHours(25));
        assertThat(fixture.certService.retireRotating(1)).isEqualTo(1);
        assertThat(fixture.certService.retireRotating(10)).isEqualTo(1);
    }

    @Test
    @DisplayName("到期提醒：30 天内到期的证书必须能被扫出来（否则某天全量回调会突然验签失败）")
    void expiringCertsAreScanned() {
        fixture.certService.importCert(MERCHANT_ID, "SERIAL-EXP", PEM, AppFixture.DEFAULT_NOW,
            AppFixture.DEFAULT_NOW.plus(Duration.ofDays(20)), CONTEXT);
        fixture.certService.importCert(MERCHANT_ID, "SERIAL-OK", PEM, AppFixture.DEFAULT_NOW,
            AppFixture.DEFAULT_NOW.plus(Duration.ofDays(365)), CONTEXT);
        fixture.certService.importCert(MERCHANT_ID, "SERIAL-NEXT", PEM, AppFixture.DEFAULT_NOW,
            AppFixture.DEFAULT_NOW.plus(Duration.ofDays(90)), CONTEXT);

        assertThat(fixture.certService.expiringWithin(Duration.ofDays(30)))
            .extracting(MerchantCert::serialNo).containsExactly("SERIAL-EXP");
        assertThat(fixture.certService.expiringWithin(Duration.ofDays(365))).hasSize(3);
    }

    @Test
    @DisplayName("吊销：状态转 RETIRED 并写审计；证书不存在给出 20004")
    void revokeRetiresTheCert() {
        fixture.certService.importCert(MERCHANT_ID, "SERIAL-REVOKE", PEM,
            AppFixture.DEFAULT_NOW, AppFixture.DEFAULT_NOW.plus(Duration.ofDays(365)), CONTEXT);
        long certId = fixture.certs.lastInsertedId();

        fixture.certService.revoke(certId, "私钥疑似泄露", CONTEXT);

        assertThat(fixture.certs.findById(certId).orElseThrow().status())
            .isEqualTo(MerchantCert.CertStatus.RETIRED);
        assertThat(fixture.certService.hasActiveCert(MERCHANT_ID)).isFalse();
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.CERT_REVOKE);
        TestErrors.assertCode(ErrorCodes.CERT_EXPIRED, () -> fixture.certService.revoke(404L, "x", CONTEXT));
    }

    @Test
    @DisplayName("证书列表受数据范围约束；已退役的证书默认不展示")
    void listRespectsDataScope() {
        fixture.certService.importCert(MERCHANT_ID, "SERIAL-LIST", PEM,
            AppFixture.DEFAULT_NOW, AppFixture.DEFAULT_NOW.plus(Duration.ofDays(365)), CONTEXT);
        fixture.certService.revoke(fixture.certs.lastInsertedId(), "轮换完成", CONTEXT);

        assertThat(fixture.certService.list(MERCHANT_ID, false, DataScope.all())).isEmpty();
        assertThat(fixture.certService.list(MERCHANT_ID, true, DataScope.all())).hasSize(1);
        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED,
            () -> fixture.certService.list(MERCHANT_ID, true, DataScope.ofMerchants(Set.of(999L))));
        assertThat(CertApplicationService.ROTATING_GRACE).isEqualTo(Duration.ofHours(24));
    }
}
