package io.github.wxmc.domain.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 门店聚合的不变式（企划书 7.1 store 表 / 13.7 门店业绩口径）。
 *
 * <p>这里守两类容易"看起来没问题、事后极难修"的规则：</p>
 * <ol>
 *   <li><b>编码与名称的边界必须与 DDL 一致</b>：领域放过了 {@code VARCHAR(32)} 装不下的编码，
 *       落库时会被静默截断，于是"同一家店"在库里变成两行；</li>
 *   <li><b>状态迁移必须幂等</b>：前端重试/连点在后台很常见，非幂等的启停会让 version 无意义地涨，
 *       乐观锁的期望版本逐步错位，最后表现为"偶发保存失败"。</li>
 * </ol>
 */
class StoreTest {

    private static final Instant NOW = Instant.parse("2026-12-06T03:00:00Z");

    private static Store newStore() {
        return Store.create(9L, "SH0001", "上海静安店", NOW);
    }

    @Test
    @DisplayName("新建门店：默认 ACTIVE、version=0、租户缺省为 0、创建与更新时间一致")
    void createUsesSaneDefaults() {
        Store store = newStore();

        assertThat(store.id()).isZero();
        assertThat(store.status()).isEqualTo(StoreStatus.ACTIVE);
        assertThat(store.status().canAcceptOrder()).isTrue();
        assertThat(store.version()).isZero();
        assertThat(store.tenantId()).isEqualTo("0");
        assertThat(store.merchantId()).isEqualTo(9L);
        assertThat(store.createdAt()).isEqualTo(NOW);
        assertThat(store.updatedAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("门店编码：长度 6~32，仅允许字母数字下划线中划线（与 VARCHAR(32) 对齐）")
    void storeCodeIsValidated() {
        assertThatThrownBy(() -> Store.create(9L, "SH001", "短编码", NOW))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.PARAM_INVALID);
        assertThatThrownBy(() -> Store.create(9L, "上海静安店01", "中文编码", NOW))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Store.create(9L, "SH 0001", "含空格", NOW))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Store.create(9L, "A".repeat(33), "超长编码", NOW))
            .isInstanceOf(DomainException.class);

        // 边界值必须放行：正好 6 位与 32 位是业务侧真会用到的形状
        assertThat(Store.create(9L, "AB1234", "六位编码", NOW).storeCode()).isEqualTo("AB1234");
        assertThat(Store.create(9L, "Z".repeat(32), "三十二位", NOW).storeCode()).hasSize(32);
        assertThat(Store.create(9L, "sh-store_01", "混合符号", NOW).storeCode()).isEqualTo("sh-store_01");
    }

    @Test
    @DisplayName("门店名称：必填、空白拒绝、不超过 64 字")
    void storeNameIsValidated() {
        assertThatThrownBy(() -> Store.create(9L, "SH0002", null, NOW)).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Store.create(9L, "SH0002", "   ", NOW)).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> Store.create(9L, "SH0002", "店".repeat(65), NOW))
            .isInstanceOf(DomainException.class);
        assertThat(Store.create(9L, "SH0002", "店".repeat(64), NOW).storeName()).hasSize(64);
    }

    @Test
    @DisplayName("门店必须归属商户：merchantId 缺失直接拒绝（否则业绩统计会落到无主门店）")
    void merchantIdIsRequired() {
        assertThatThrownBy(() -> Store.create(0L, "SH0003", "无主门店", NOW))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.PARAM_INVALID);
    }

    @Test
    @DisplayName("停用/启用幂等：重复调用不递增版本，也不推进 updatedAt")
    void statusTransitionsAreIdempotent() {
        Store store = newStore();
        Instant later = NOW.plusSeconds(60);

        store.disable(later);
        assertThat(store.status()).isEqualTo(StoreStatus.DISABLED);
        assertThat(store.status().canAcceptOrder()).isFalse();
        assertThat(store.version()).isEqualTo(1);

        store.disable(later.plusSeconds(60));
        assertThat(store.version()).as("已停用再停用必须是空操作").isEqualTo(1);
        assertThat(store.updatedAt()).isEqualTo(later);

        store.enable(later.plusSeconds(120));
        assertThat(store.status()).isEqualTo(StoreStatus.ACTIVE);
        assertThat(store.version()).isEqualTo(2);

        store.enable(later.plusSeconds(180));
        assertThat(store.version()).as("已启用再启用必须是空操作").isEqualTo(2);
    }

    @Test
    @DisplayName("改名：同名幂等；真实改名递增版本并刷新 updatedAt，编码永不改变")
    void renameBumpsVersionOnlyWhenChanged() {
        Store store = newStore();

        store.rename("上海静安店", NOW.plusSeconds(10));
        assertThat(store.version()).isZero();
        assertThat(store.updatedAt()).isEqualTo(NOW);

        store.rename("上海静安旗舰店", NOW.plusSeconds(20));
        assertThat(store.storeName()).isEqualTo("上海静安旗舰店");
        assertThat(store.storeCode()).as("编码是对外标识，改名不能动它").isEqualTo("SH0001");
        assertThat(store.version()).isEqualTo(1);
        assertThat(store.updatedAt()).isEqualTo(NOW.plusSeconds(20));
    }

    @Test
    @DisplayName("assignId：只允许从 0 赋一次，改写主键会让乐观锁对到别人的行上")
    void assignIdIsWriteOnce() {
        Store store = newStore();

        store.assignId(77L);
        assertThat(store.id()).isEqualTo(77L);
        store.assignId(77L);
        assertThat(store.id()).isEqualTo(77L);
        assertThatThrownBy(() -> store.assignId(88L)).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> store.assignId(0L)).isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("Builder 重建：仓储读回的行必须能原样还原（版本、状态、时间都不丢）")
    void builderRoundTrip() {
        Store store = Store.builder()
            .id(5L)
            .tenantId("t1")
            .merchantId(9L)
            .storeCode("SH0009")
            .storeName("重建门店")
            .status(StoreStatus.DISABLED)
            .version(3)
            .createdAt(NOW)
            .updatedAt(NOW.plusSeconds(30))
            .build();

        assertThat(store.id()).isEqualTo(5L);
        assertThat(store.tenantId()).isEqualTo("t1");
        assertThat(store.status()).isEqualTo(StoreStatus.DISABLED);
        assertThat(store.version()).isEqualTo(3);
        assertThat(store.updatedAt()).isEqualTo(NOW.plusSeconds(30));
    }
}
