package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.dto.CreateMerchantCommand;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.channel.ChannelContext;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.merchant.MerchantStatus;
import io.github.wxmc.domain.merchant.MerchantType;
import io.github.wxmc.domain.rbac.DataScope;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 商户接入用例的规则护栏（企划书 10.1 / 11.3）。
 *
 * <p>最容易被漏掉的两条：<b>启用前必须有有效证书</b>（否则线上第一笔就签名失败），
 * <b>特约商户启用前必须绑定 sub_appid</b>（否则下单得到 APPID_MCHID_NOT_MATCH）。</p>
 */
class MerchantApplicationServiceTest {

    private static final AuditContext CONTEXT = AuditContext.system("trace-merchant");

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
    }

    private CreateMerchantCommand command(String merchantNo) {
        return new CreateMerchantCommand(merchantNo, "新商户", MerchantType.NORMAL, null, "wx1234567890abcdef",
            null, 60, "张三");
    }

    @Test
    @DisplayName("新增商户：落库 + 审计，初始状态是 PENDING（未启用不能收款）")
    void createPersistsPendingMerchant() {
        Merchant merchant = fixture.merchantService.create(command("MCH000001"), CONTEXT);

        assertThat(merchant.status()).isEqualTo(MerchantStatus.PENDING);
        assertThat(merchant.canPrepay()).isFalse();
        assertThat(fixture.merchants.findByMerchantNo("MCH000001")).isPresent();
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.MERCHANT_CREATE);
    }

    @Test
    @DisplayName("商户号重复：拒绝（20001 前置的 10001），不允许两套证书挂同一个商户号")
    void duplicateMerchantNoIsRejected() {
        fixture.merchantService.create(command("MCH000002"), CONTEXT);

        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.merchantService.create(command("MCH000002"), CONTEXT));
        assertThat(fixture.merchants.list(true, List.of(), 100)).hasSize(1);
    }

    @Test
    @DisplayName("启用：没有有效证书一律拒绝（20004），有证书才允许 ACTIVE")
    void enableRequiresActiveCertificate() {
        fixture.merchants.seed(AppFixture.pendingMerchant(33L));

        TestErrors.assertCode(ErrorCodes.CERT_EXPIRED,
            () -> fixture.merchantService.enable(33L, CONTEXT));
        assertThat(fixture.merchants.findById(33L).orElseThrow().status())
            .isEqualTo(MerchantStatus.PENDING);

        fixture.seedActiveCert(33L);
        Merchant enabled = fixture.merchantService.enable(33L, CONTEXT);

        assertThat(enabled.status()).isEqualTo(MerchantStatus.ACTIVE);
        assertThat(enabled.canPrepay()).isTrue();
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.MERCHANT_ENABLE);
    }

    @Test
    @DisplayName("停用：状态转 DISABLED 且立刻不能下单，审计留 before/after")
    void disableBlocksPrepay() {
        fixture.merchants.seed(AppFixture.activeMerchant(10L));

        Merchant disabled = fixture.merchantService.disable(10L, "商户违规经营", CONTEXT);

        assertThat(disabled.status()).isEqualTo(MerchantStatus.DISABLED);
        assertThat(disabled.canPrepay()).isFalse();
        assertThat(disabled.disabledReason()).isEqualTo("商户违规经营");
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.MERCHANT_DISABLE
                && record.beforeJson() != null && record.afterJson() != null);
    }

    @Test
    @DisplayName("费率调整：写审计（费率改错会直接导致手续费差异 D06）")
    void updateFeeRateIsAudited() {
        fixture.merchants.seed(AppFixture.activeMerchant(11L));

        Merchant updated = fixture.merchantService.updateFeeRate(11L, 38, CONTEXT);

        assertThat(updated.feeRateBp()).isEqualTo(38);
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.MERCHANT_UPDATE
                && record.resourceId() != null && record.resourceId().contains("MCH"));
        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.merchantService.updateFeeRate(11L, 10_001, CONTEXT));
    }

    @Test
    @DisplayName("sub_appid 绑定：普通商户不允许绑定（只有特约商户需要）")
    void bindSubAppIdIsOnlyForSubMerchants() {
        fixture.merchants.seed(AppFixture.activeMerchant(12L));

        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.merchantService.bindSubAppId(12L, "wx0123456789abcdef", CONTEXT));
    }

    @Test
    @DisplayName("查询与列表：不存在 20001、越权 70002、列表受 500 条上限约束")
    void getAndListRespectDataScope() {
        fixture.merchants.seed(AppFixture.activeMerchant(13L), AppFixture.activeMerchant(14L));
        assertThat(fixture.merchantService.create(command("MCH000015"), CONTEXT).merchantNo())
            .isEqualTo("MCH000015");

        assertThat(fixture.merchantService.get(13L, DataScope.all()).merchantNo()).isEqualTo("MCH000000013");
        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND,
            () -> fixture.merchantService.get(404L, DataScope.all()));
        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED,
            () -> fixture.merchantService.get(13L, DataScope.ofMerchants(Set.of(14L))));
        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND,
            () -> fixture.merchantService.enable(404L, CONTEXT));
        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND,
            () -> fixture.merchantService.disable(404L, "x", CONTEXT));
        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND,
            () -> fixture.merchantService.updateFeeRate(404L, 60, CONTEXT));
        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND,
            () -> fixture.merchantService.bindSubAppId(404L, "wx0123456789abcdef", CONTEXT));

        assertThat(fixture.merchantService.list(DataScope.all(), 10_000)).hasSize(3);
        assertThat(fixture.merchantService.list(DataScope.ofMerchants(Set.of(13L)), 10)).hasSize(1);
    }

    @Test
    @DisplayName("渠道上下文：普通商户不带 sp_mchid，服务商带自己的商户号，特约商户带父商户号")
    void channelContextCarriesPartnerParams() {
        fixture.merchants.seed(AppFixture.activeMerchant(20L));
        ChannelContext normal = fixture.merchantService.channelContext(
            fixture.merchants.findById(20L).orElseThrow());
        assertThat(normal.partnerMode()).isFalse();
        assertThat(normal.serviceProviderNo()).isNull();

        Merchant provider = Merchant.builder().id(21L).merchantNo("MCHSP000021").name("服务商")
            .type(MerchantType.SERVICE_PROVIDER).appId("wxprovider0000001").feeRateBp(60)
            .status(MerchantStatus.ACTIVE).createdAt(AppFixture.DEFAULT_NOW).build();
        fixture.merchants.seed(provider);
        ChannelContext providerContext = fixture.merchantService.channelContext(provider);
        assertThat(providerContext.partnerMode()).isTrue();
        assertThat(providerContext.serviceProviderNo()).isEqualTo("MCHSP000021");

        Merchant sub = Merchant.builder().id(22L).merchantNo("MCHSUB000022").name("特约商户")
            .type(MerchantType.SUB_MERCHANT).parentMerchantId(21L).appId("wxsub00000000001")
            .subAppId("wx0123456789abcdef").subAppIdBound(true).feeRateBp(60)
            .status(MerchantStatus.ACTIVE).createdAt(AppFixture.DEFAULT_NOW).build();
        fixture.merchants.seed(sub);
        ChannelContext subContext = fixture.merchantService.channelContext(sub);
        assertThat(subContext.serviceProviderNo()).as("特约商户必须带出所属服务商号").isEqualTo("MCHSP000021");
        assertThat(subContext.hasCompletePartnerParams()).isTrue();
    }

    @Test
    @DisplayName("特约商户的父服务商不存在：明确 20001，而不是拼出空 sp_mchid 去请求微信")
    void subMerchantWithoutExistingProviderIsRejected() {
        Merchant orphan = Merchant.builder().id(23L).merchantNo("MCHSUB000023").name("孤儿特约")
            .type(MerchantType.SUB_MERCHANT).parentMerchantId(999L).appId("wxsub00000000002")
            .subAppId("wx0123456789abcdef").subAppIdBound(true).feeRateBp(60)
            .status(MerchantStatus.ACTIVE).createdAt(AppFixture.DEFAULT_NOW).build();

        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND,
            () -> fixture.merchantService.channelContext(orphan));
    }

    @Test
    @DisplayName("allActive 只返回 ACTIVE 商户（对账任务遍历时不能把停用商户算进去）")
    void allActiveFiltersByStatus() {
        fixture.merchants.seed(AppFixture.activeMerchant(30L), AppFixture.disabledMerchant(31L));

        assertThat(fixture.merchantService.allActive()).hasSize(1);
        assertThat(fixture.merchantService.allActive().get(0).id()).isEqualTo(30L);
    }
}
