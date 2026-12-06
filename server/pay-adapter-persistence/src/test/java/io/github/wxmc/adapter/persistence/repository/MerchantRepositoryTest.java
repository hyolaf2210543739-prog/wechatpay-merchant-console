package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.merchant.MerchantStatus;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcMerchantRepository} 集成测试。
 *
 * <p>商户主档是"启用前必须拦住"的那张表（没有证书不许启用、特约商户必须绑 sub_appid），
 * 因此这里既验证乐观锁与归属字段，也验证 L3 手机号字段确实以密文落库。</p>
 */
class MerchantRepositoryTest extends RepositoryTestSupport {

    private JdbcMerchantRepository repository() {
        return new JdbcMerchantRepository(db.dataSource(), TestFixtures.FIXED_CLOCK, cipher);
    }

    @Test
    @DisplayName("插入与读取：主键返回、状态与费率往返一致、手机号为空")
    void insertPersistsMerchant() {
        JdbcMerchantRepository repository = repository();
        Merchant merchant = TestFixtures.pendingMerchant("MCH0001");

        long id = repository.insert(merchant);

        assertThat(id).isPositive();
        Merchant loaded = repository.findById(id).orElseThrow();
        assertThat(loaded.merchantNo()).isEqualTo("MCH0001");
        assertThat(loaded.status()).isEqualTo(MerchantStatus.PENDING);
        assertThat(loaded.feeRateBp()).isEqualTo(60);
        assertThat(loaded.contactName()).isEqualTo("张三");
        assertThat(loaded.createdAt()).isEqualTo(TestFixtures.NOW);
        assertThat(repository.findContactPhone(id)).isEmpty();
    }

    @Test
    @DisplayName("启用：状态与版本一起落库（UPDATE 命中）")
    void activatePersistsStatusAndVersion() {
        JdbcMerchantRepository repository = repository();
        long id = repository.insert(TestFixtures.pendingMerchant("MCH0002"));

        Merchant merchant = repository.findById(id).orElseThrow();
        merchant.activate(true, TestFixtures.NOW.plusSeconds(1));
        assertThat(repository.update(merchant)).isTrue();

        Merchant stored = repository.findById(id).orElseThrow();
        assertThat(stored.status()).isEqualTo(MerchantStatus.ACTIVE);
        assertThat(stored.version()).isEqualTo(1);
        assertThat(repository.findAllActive()).extracting(Merchant::merchantNo).containsExactly("MCH0002");
    }

    @Test
    @DisplayName("乐观锁：过期版本的更新失败，库里保留先写者的值")
    void updateRejectsStaleVersion() {
        JdbcMerchantRepository repository = repository();
        long id = repository.insert(TestFixtures.pendingMerchant("MCH0003"));

        Merchant first = repository.findById(id).orElseThrow();
        Merchant stale = repository.findById(id).orElseThrow();
        first.disable("风控停用", TestFixtures.NOW.plusSeconds(1));
        stale.disable("另一次停用", TestFixtures.NOW.plusSeconds(2));

        assertThat(repository.update(first)).isTrue();
        assertThat(repository.update(stale)).isFalse();
        assertThat(repository.findById(id).orElseThrow().disabledReason()).isEqualTo("风控停用");
    }

    @Test
    @DisplayName("查询：按商户号、按 id 集合、数据范围列表")
    void findsByMerchantNoAndScope() {
        JdbcMerchantRepository repository = repository();
        long firstId = repository.insert(TestFixtures.pendingMerchant("MCH0004"));
        long secondId = repository.insert(TestFixtures.pendingMerchant("MCH0005"));

        assertThat(repository.findByMerchantNo("MCH0004")).map(Merchant::id).contains(firstId);
        assertThat(repository.findByMerchantNo("MCH9999")).isEmpty();
        assertThat(repository.findByIds(List.of(firstId, secondId))).hasSize(2);
        assertThat(repository.findByIds(List.of())).isEmpty();
        assertThat(repository.list(false, List.of(), 10)).as("空数据范围返回空").isEmpty();
        assertThat(repository.list(false, List.of(firstId), 10)).hasSize(1);
        assertThat(repository.list(true, List.of(), 10)).hasSize(2);
    }

    @Test
    @DisplayName("L3 字段：联系人手机号以信封加密落库，且可解密回读")
    void contactPhoneIsEncryptedAtRest() {
        JdbcMerchantRepository repository = repository();
        long id = repository.insert(TestFixtures.pendingMerchant("MCH0006"));

        assertThat(repository.updateContactPhone(id, "13800001111")).isTrue();

        byte[] stored = db.jdbc().queryForObject("SELECT contact_phone_cipher FROM merchant WHERE id = ?",
            byte[].class, id);
        assertThat(new String(stored, StandardCharsets.UTF_8)).doesNotContain("13800001111").startsWith("v1|");
        assertThat(repository.findContactPhone(id)).contains("13800001111");
    }

    @Test
    @DisplayName("行锁读取与过期扫描：findByIdForUpdate 在事务内可用")
    void readsForUpdate() {
        JdbcMerchantRepository repository = repository();
        long id = repository.insert(TestFixtures.subMerchant("MCH0007", 1L).build());

        java.util.Optional<Merchant> locked = db.tx().execute(status -> repository.findByIdForUpdate(id));
        assertThat(locked).isPresent();
        Merchant stored = locked.orElseThrow();
        assertThat(stored.type()).isEqualTo(io.github.wxmc.domain.merchant.MerchantType.SUB_MERCHANT);
        assertThat(stored.parentMerchantId()).isEqualTo(1L);
        assertThat(stored.subAppIdBound()).isTrue();
    }

    @Test
    @DisplayName("数据范围类型：ACTIVE 商户与 PENDING 商户在 findAllActive 中区分开")
    void findAllActiveOnlyReturnsActiveMerchants() {
        JdbcMerchantRepository repository = repository();
        long activeId = repository.insert(TestFixtures.pendingMerchant("MCH0008"));
        repository.insert(TestFixtures.pendingMerchant("MCH0009"));
        Merchant active = repository.findById(activeId).orElseThrow();
        active.activate(true, TestFixtures.NOW);
        repository.update(active);

        assertThat(repository.findAllActive()).extracting(Merchant::merchantNo).containsExactly("MCH0008");
    }
}
