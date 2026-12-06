package io.github.wxmc.domain.rbac;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DataScopeTest {

    @Test
    @DisplayName("ALL 与空集合语义不同：ALL 全可见，none 一个都不可见")
    void allVersusNone() {
        assertThat(DataScope.all().allowsMerchant(999L)).isTrue();
        assertThat(DataScope.all().allowsStore(999L)).isTrue();
        assertThat(DataScope.all().isEmpty()).isFalse();

        assertThat(DataScope.none().allowsMerchant(999L)).isFalse();
        assertThat(DataScope.none().allowsStore(999L)).isFalse();
        assertThat(DataScope.none().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("商户维度：越权抛 70002，且不泄露归属信息")
    void merchantScope() {
        DataScope scope = DataScope.ofMerchants(Set.of(1L, 2L));
        assertThat(scope.allowsMerchant(1L)).isTrue();
        assertThat(scope.allowsMerchant(3L)).isFalse();
        scope.requireMerchantAccess(2L);
        assertThatThrownBy(() -> scope.requireMerchantAccess(3L))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.DATA_SCOPE_DENIED);
    }

    @Test
    @DisplayName("门店维度：门店白名单之外不可见，空门店按商户维度判定")
    void storeScope() {
        DataScope scope = DataScope.ofStores(Set.of(10L, 11L));
        assertThat(scope.allowsStore(10L)).isTrue();
        assertThat(scope.allowsStore(12L)).isFalse();
        assertThat(scope.allowsStore(null)).isFalse();

        DataScope merchant = DataScope.ofMerchants(Set.of(1L));
        assertThat(merchant.allowsStore(null)).isTrue();
        assertThat(merchant.allowsStore(5L)).isFalse();
    }

    @Test
    @DisplayName("多角色合并：任一角色 ALL 即全可见，否则取并集")
    void unionOfRoles() {
        assertThat(DataScope.union(List.of(
            DataScope.ofMerchants(Set.of(1L)), DataScope.all())).type()).isEqualTo(DataScopeType.ALL);
        DataScope merged = DataScope.union(List.of(
            DataScope.ofMerchants(Set.of(1L)), DataScope.ofMerchants(Set.of(2L))));
        assertThat(merged.merchantIds()).containsExactlyInAnyOrder(1L, 2L);
        assertThat(DataScope.union(List.of()).isEmpty()).isTrue();
        assertThat(DataScope.union(null).isEmpty()).isTrue();

        DataScope withStores = DataScope.union(List.of(
            DataScope.ofMerchants(Set.of(1L)), DataScope.ofStores(Set.of(10L))));
        assertThat(withStores.type()).isEqualTo(DataScopeType.STORE);
        assertThat(withStores.storeIds()).containsExactly(10L);
    }

    @Test
    @DisplayName("权限码可反查，未知码报错")
    void permissions() {
        assertThat(Permission.ofCode("refund:approve")).isEqualTo(Permission.REFUND_APPROVE);
        assertThatThrownBy(() -> Permission.ofCode("nope")).isInstanceOf(IllegalArgumentException.class);
        assertThat(Permission.values()).hasSizeGreaterThan(10);
    }
}
