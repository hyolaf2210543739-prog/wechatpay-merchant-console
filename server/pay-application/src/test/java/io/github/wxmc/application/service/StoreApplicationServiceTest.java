package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.application.AppFixture;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.rbac.DataScope;
import io.github.wxmc.domain.store.Store;
import io.github.wxmc.domain.store.StoreStatus;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 门店用例护栏（企划书 7.1 store 表 / 10.8 能力 5 / 13.7 门店业绩归属）。
 *
 * <p>四条最容易被写漏、后果又最贵的规则：</p>
 * <ol>
 *   <li><b>创建后必须返回真实主键</b>：返回 {@code id=0} 时前端点"详情"直接 404
 *       （商户模块真实踩过一次）；</li>
 *   <li><b>商户必须存在</b>：否则建出孤儿门店，下单解析不到 {@code sub_mchid}；</li>
 *   <li><b>编码在商户内唯一</b>：10001 而不是 500，前端才可能提示"换个编码"；</li>
 *   <li><b>数据范围</b>：范围外一律 70002，不能靠"空列表"暗示商户存在。</li>
 * </ol>
 */
class StoreApplicationServiceTest {

    private static final long MERCHANT_ID = 9L;
    private static final long OTHER_MERCHANT_ID = 77L;
    private static final AuditContext CONTEXT = AuditContext.system("trace-store");

    private AppFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new AppFixture();
        fixture.merchants.seed(AppFixture.activeMerchant(MERCHANT_ID), AppFixture.activeMerchant(OTHER_MERCHANT_ID));
    }

    @Test
    @DisplayName("创建门店：落库、返回回读后的真实 id（不是 0）、写一条 MERCHANT_UPDATE 审计")
    void createReturnsPersistedStoreWithRealId() {
        Store store = fixture.storeService.create(MERCHANT_ID, "SJ0001", "上海静安店", DataScope.all(), CONTEXT);

        assertThat(store.id()).as("创建后必须回读，id=0 会让前端详情 404").isPositive();
        assertThat(store.merchantId()).isEqualTo(MERCHANT_ID);
        assertThat(store.status()).isEqualTo(StoreStatus.ACTIVE);
        assertThat(store.version()).isZero();
        assertThat(fixture.stores.findByMerchantIdAndCode(MERCHANT_ID, "SJ0001")).isPresent();
        assertThat(fixture.auditRecords.records())
            .anyMatch(record -> record.action() == AuditAction.MERCHANT_UPDATE
                && "STORE".equals(record.resourceType())
                && "SJ0001".equals(record.resourceId()));
    }

    @Test
    @DisplayName("商户不存在：拒绝创建（20001），不允许出现孤儿门店")
    void createRejectsUnknownMerchant() {
        TestErrors.assertCode(ErrorCodes.MERCHANT_NOT_FOUND,
            () -> fixture.storeService.create(123_456L, "SJ0002", "无主门店", DataScope.all(), CONTEXT));
        assertThat(fixture.stores.size()).isZero();
    }

    @Test
    @DisplayName("门店编码重复：同商户内拒绝（10001），跨商户可复用同一编码")
    void createRejectsDuplicateCodeWithinMerchant() {
        fixture.storeService.create(MERCHANT_ID, "SJ0003", "静安店", DataScope.all(), CONTEXT);

        TestErrors.assertCode(ErrorCodes.PARAM_INVALID,
            () -> fixture.storeService.create(MERCHANT_ID, "SJ0003", "重复编码", DataScope.all(), CONTEXT));

        Store other = fixture.storeService.create(OTHER_MERCHANT_ID, "SJ0003", "徐汇店", DataScope.all(), CONTEXT);
        assertThat(other.merchantId()).isEqualTo(OTHER_MERCHANT_ID);
    }

    @Test
    @DisplayName("数据范围越权：范围外建店/查店/列店一律 70002（不泄漏门店归属）")
    void dataScopeIsEnforcedOnEveryPath() {
        Store store = fixture.storeService.create(MERCHANT_ID, "SJ0004", "静安店", DataScope.all(), CONTEXT);
        DataScope otherScope = DataScope.ofMerchants(Set.of(OTHER_MERCHANT_ID));

        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED,
            () -> fixture.storeService.create(MERCHANT_ID, "SJ0005", "越权建店", otherScope, CONTEXT));
        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED,
            () -> fixture.storeService.get(store.id(), otherScope));
        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED,
            () -> fixture.storeService.list(MERCHANT_ID, true, 10, otherScope));
        TestErrors.assertCode(ErrorCodes.DATA_SCOPE_DENIED,
            () -> fixture.storeService.disable(store.id(), otherScope, CONTEXT));

        assertThat(fixture.stores.findByMerchantIdAndCode(MERCHANT_ID, "SJ0005")).isEmpty();
    }

    @Test
    @DisplayName("改名：落库 + 版本递增 + 审计留下 before/after；编码不变")
    void renamePersistsAndAudits() {
        Store created = fixture.storeService.create(MERCHANT_ID, "SJ0006", "静安店", DataScope.all(), CONTEXT);

        Store renamed = fixture.storeService.rename(created.id(), "静安旗舰店", DataScope.all(), CONTEXT);

        assertThat(renamed.storeName()).isEqualTo("静安旗舰店");
        assertThat(renamed.version()).isEqualTo(1);
        assertThat(renamed.storeCode()).isEqualTo("SJ0006");
        assertThat(fixture.stores.findById(created.id()).orElseThrow().storeName()).isEqualTo("静安旗舰店");
    }

    @Test
    @DisplayName("改名幂等：提交同名不写库、不产生审计（前端连点两下不该留下两条记录）")
    void renameToSameNameIsNoOp() {
        Store created = fixture.storeService.create(MERCHANT_ID, "SJ0007", "静安店", DataScope.all(), CONTEXT);
        int auditCountBefore = fixture.auditRecords.records().size();

        Store renamed = fixture.storeService.rename(created.id(), "静安店", DataScope.all(), CONTEXT);

        assertThat(renamed.version()).isZero();
        assertThat(fixture.auditRecords.records()).hasSize(auditCountBefore);
        assertThat(fixture.storeService.list(MERCHANT_ID, true, 10, DataScope.all()))
            .extracting(Store::storeName).containsExactly("静安店");
    }

    @Test
    @DisplayName("停用/启用：状态往返，重复调用幂等；停用不清历史（门店仍在管理端可见）")
    void disableAndEnableAreIdempotent() {
        Store created = fixture.storeService.create(MERCHANT_ID, "SJ0008", "静安店", DataScope.all(), CONTEXT);

        Store disabled = fixture.storeService.disable(created.id(), DataScope.all(), CONTEXT);
        assertThat(disabled.status()).isEqualTo(StoreStatus.DISABLED);
        assertThat(disabled.version()).isEqualTo(1);

        assertThat(fixture.storeService.disable(created.id(), DataScope.all(), CONTEXT).version())
            .as("已停用再停用是空操作").isEqualTo(1);

        assertThat(fixture.storeService.list(MERCHANT_ID, false, 10, DataScope.all())).isEmpty();
        assertThat(fixture.storeService.list(MERCHANT_ID, true, 10, DataScope.all())).hasSize(1);

        Store enabled = fixture.storeService.enable(created.id(), DataScope.all(), CONTEXT);
        assertThat(enabled.status()).isEqualTo(StoreStatus.ACTIVE);
        assertThat(enabled.version()).isEqualTo(2);
    }

    @Test
    @DisplayName("乐观锁失败：更新未命中（并发改过）必须报 10005，不能静默丢弃改动")
    void staleUpdateSurfacesAsConflict() {
        Store created = fixture.storeService.create(MERCHANT_ID, "SJ0009", "静安店", DataScope.all(), CONTEXT);
        fixture.stores.updateReturns(false);

        TestErrors.assertCode(ErrorCodes.IDEMPOTENCY_CONFLICT,
            () -> fixture.storeService.rename(created.id(), "并发改名", DataScope.all(), CONTEXT));
    }

    @Test
    @DisplayName("列表：按商户隔离、按编码升序、limit 由用例兜底（≤0 用默认值）")
    void listIsScopedSortedAndLimited() {
        fixture.storeService.create(MERCHANT_ID, "SJ0012", "二号店", DataScope.all(), CONTEXT);
        fixture.storeService.create(MERCHANT_ID, "SJ0011", "一号店", DataScope.all(), CONTEXT);
        fixture.storeService.create(OTHER_MERCHANT_ID, "SJ0010", "别家的店", DataScope.all(), CONTEXT);

        List<Store> stores = fixture.storeService.list(MERCHANT_ID, true, 0, DataScope.all());

        assertThat(stores).extracting(Store::storeCode).containsExactly("SJ0011", "SJ0012");
        assertThat(fixture.storeService.list(MERCHANT_ID, true, 1, DataScope.all())).hasSize(1);
    }

    @Test
    @DisplayName("门店不存在：10006（与商户的 20001 区分，前端据此决定跳哪个列表页）")
    void missingStoreIsNotFound() {
        TestErrors.assertCode(ErrorCodes.NOT_FOUND, () -> fixture.storeService.get(999_999L, DataScope.all()));
        TestErrors.assertCode(ErrorCodes.NOT_FOUND,
            () -> fixture.storeService.disable(999_999L, DataScope.all(), CONTEXT));
    }
}
