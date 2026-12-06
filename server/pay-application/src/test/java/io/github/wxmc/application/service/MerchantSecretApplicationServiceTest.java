package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.rbac.DataScope;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 商户密钥维护（企划书 11.3 / 22.3）。
 *
 * <p>三条纪律：明文不落库不落日志、APIv3 密钥必须恰好 32 字节（否则回调永远解不开）、
 * 审计只记 KEK 与版本，绝不记内容。</p>
 */
class MerchantSecretApplicationServiceTest {

    private static final long MERCHANT_ID = 88L;
    private static final String API_V3_KEY = "0123456789abcdef0123456789abcdef";
    private static final AuditContext CONTEXT = AuditContext.system("trace-secret");

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.merchants.seed(AppFixture.activeMerchant(MERCHANT_ID));
    }

    @Test
    @DisplayName("写入 APIv3 密钥：信封加密后落库，审计只留 kekId 与版本，绝不出现明文")
    void setApiV3KeySealsBeforePersisting() {
        fixture.secretService.setApiV3Key(MERCHANT_ID, API_V3_KEY, DataScope.all(), CONTEXT);

        var sealed = fixture.merchantSecrets.findApiV3Key(MERCHANT_ID).orElseThrow();
        assertThat(sealed.cipherText()).startsWith("sealed::");
        assertThat(sealed.cipherText()).doesNotContain(API_V3_KEY);
        assertThat(fixture.cipher.open(sealed)).isEqualTo(API_V3_KEY);
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.CONFIG_CHANGE
                && "MERCHANT_SECRET".equals(record.resourceType())
                && record.afterJson() != null
                && record.afterJson().contains("API_V3_KEY")
                && !record.afterJson().contains(API_V3_KEY));
    }

    @Test
    @DisplayName("APIv3 密钥长度必须是 32 字节：短一位都拒（长度错＝回调永远解不开）")
    void apiV3KeyLengthIsEnforced() {
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.secretService.setApiV3Key(MERCHANT_ID,
            API_V3_KEY.substring(1), DataScope.all(), CONTEXT));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.secretService.setApiV3Key(MERCHANT_ID,
            API_V3_KEY + "x", DataScope.all(), CONTEXT));
        assertThat(fixture.merchantSecrets.findApiV3Key(MERCHANT_ID)).isEmpty();
        assertThat(fixture.log.count("secret.saveApiV3Key")).isZero();
    }

    @Test
    @DisplayName("AppSecret 长度 16~128：越界拒绝；合法则加密落库")
    void appSecretLengthIsEnforced() {
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.secretService.setAppSecret(MERCHANT_ID, "too-short", DataScope.all(), CONTEXT));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID, () -> fixture.secretService.setAppSecret(MERCHANT_ID,
            "x".repeat(129), DataScope.all(), CONTEXT));

        fixture.secretService.setAppSecret(MERCHANT_ID, "appsecret-0123456789", DataScope.all(), CONTEXT);

        var sealed = fixture.merchantSecrets.findAppSecret(MERCHANT_ID).orElseThrow();
        assertThat(sealed.cipherText()).doesNotContain("appsecret-0123456789");
        assertThat(fixture.cipher.open(sealed)).isEqualTo("appsecret-0123456789");
    }

    @Test
    @DisplayName("状态查询只回答“配没配”，不返回任何密文或明文")
    void statusOnlyReportsConfiguredFlags() {
        assertThat(fixture.secretService.status(MERCHANT_ID, DataScope.all()))
            .containsEntry("apiV3KeyConfigured", false)
            .containsEntry("appSecretConfigured", false);

        fixture.secretService.setApiV3Key(MERCHANT_ID, API_V3_KEY, DataScope.all(), CONTEXT);

        Map<String, Boolean> status = fixture.secretService.status(MERCHANT_ID, DataScope.all());
        assertThat(status).containsEntry("apiV3KeyConfigured", true)
            .containsEntry("appSecretConfigured", false);
        assertThat(status.keySet()).containsExactlyInAnyOrder("apiV3KeyConfigured", "appSecretConfigured");
    }

    @Test
    @DisplayName("数据范围与商户存在性：越权 70002，商户不存在 20001（密钥永远不能写到别人商户上）")
    void accessAndExistenceAreChecked() {
        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED, () -> fixture.secretService.setApiV3Key(MERCHANT_ID,
            API_V3_KEY, DataScope.ofMerchants(Set.of(999L)), CONTEXT));
        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND, () -> fixture.secretService.setApiV3Key(404L,
            API_V3_KEY, DataScope.all(), CONTEXT));
        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND, () -> fixture.secretService.status(404L,
            DataScope.all()));
    }
}
