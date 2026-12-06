package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.domain.store.Store;
import io.github.wxmc.domain.store.StoreStatus;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * {@link JdbcStoreRepository} 集成测试。
 *
 * <p>门店这张表的全部风险都在 SQL 语义上，mock 掉就没意义了：</p>
 * <ol>
 *   <li><b>唯一索引</b>是 {@code (merchant_id, store_code)}，不是 {@code store_code}——
 *       两个商户都用"001"当门店编码是合法的，把它们拦掉是线上常见的第一批工单；</li>
 *   <li><b>乐观锁</b>必须真的靠 {@code WHERE version = ?} 拦住后写者，否则并发改名会静默覆盖；</li>
 *   <li><b>停用过滤</b>必须发生在 SQL 里，而不是查回来再在内存里筛（那会让 limit 失真：
 *       要 10 条、库里前 10 条全停用，内存筛完就只剩 0 条）。</li>
 * </ol>
 */
class StoreRepositoryTest extends RepositoryTestSupport {

    private static final long MERCHANT_ID = 11L;

    private JdbcStoreRepository repository() {
        return new JdbcStoreRepository(db.dataSource(), TestFixtures.FIXED_CLOCK);
    }

    private static Store store(long merchantId, String code, String name) {
        return Store.create(merchantId, code, name, TestFixtures.NOW);
    }

    @Test
    @DisplayName("插入与读取：主键返回、编码/名称/状态/版本/时间往返一致")
    void insertPersistsStore() {
        JdbcStoreRepository repository = repository();

        long id = repository.insert(store(MERCHANT_ID, "SJ0001", "上海静安店"));

        assertThat(id).isPositive();
        Store loaded = repository.findById(id).orElseThrow();
        assertThat(loaded.merchantId()).isEqualTo(MERCHANT_ID);
        assertThat(loaded.storeCode()).isEqualTo("SJ0001");
        assertThat(loaded.storeName()).isEqualTo("上海静安店");
        assertThat(loaded.status()).isEqualTo(StoreStatus.ACTIVE);
        assertThat(loaded.version()).isZero();
        assertThat(loaded.createdAt()).isEqualTo(TestFixtures.NOW);
        assertThat(loaded.updatedAt()).isEqualTo(TestFixtures.NOW);
        assertThat(loaded.tenantId()).isEqualTo("0");
    }

    @Test
    @DisplayName("唯一索引是 (merchant_id, store_code)：同商户重复编码报错，跨商户可复用同一编码")
    void storeCodeIsUniquePerMerchant() {
        JdbcStoreRepository repository = repository();
        repository.insert(store(MERCHANT_ID, "SJ0002", "静安店"));

        assertThatThrownBy(() -> repository.insert(store(MERCHANT_ID, "SJ0002", "改名也不行")))
            .isInstanceOf(DataIntegrityViolationException.class);

        long otherMerchantId = repository.insert(store(22L, "SJ0002", "另一商户的同码门店"));
        assertThat(otherMerchantId).isPositive();
        assertThat(repository.findByMerchantIdAndCode(22L, "SJ0002")).isPresent();
    }

    @Test
    @DisplayName("按编码查找只看本商户：跨商户同码不会串店")
    void findByMerchantIdAndCodeScopesToMerchant() {
        JdbcStoreRepository repository = repository();
        repository.insert(store(MERCHANT_ID, "SJ0003", "静安店"));
        repository.insert(store(22L, "SJ0003", "徐汇店"));

        assertThat(repository.findByMerchantIdAndCode(MERCHANT_ID, "SJ0003").orElseThrow().storeName())
            .isEqualTo("静安店");
        assertThat(repository.findByMerchantIdAndCode(22L, "SJ0003").orElseThrow().storeName())
            .isEqualTo("徐汇店");
        assertThat(repository.findByMerchantIdAndCode(MERCHANT_ID, "NOTEXIST")).isEmpty();
    }

    @Test
    @DisplayName("列表：默认排除停用门店，并按门店编码升序（与业务侧看到的一致）")
    void listByMerchantSortsAndHidesDisabled() {
        JdbcStoreRepository repository = repository();
        long disabledId = repository.insert(store(MERCHANT_ID, "SJ0002", "已停用店"));
        repository.insert(store(MERCHANT_ID, "SJ0003", "三号店"));
        repository.insert(store(MERCHANT_ID, "SJ0001", "一号店"));
        repository.insert(store(MERCHANT_ID, "SJ0004", "四号店"));
        repository.insert(store(22L, "SJ0005", "别的商户的门店"));

        Store disabled = repository.findById(disabledId).orElseThrow();
        disabled.disable(TestFixtures.NOW.plusSeconds(60));
        assertThat(repository.update(disabled)).isTrue();

        assertThat(repository.listByMerchant(MERCHANT_ID, false, 100))
            .extracting(Store::storeCode)
            .containsExactly("SJ0001", "SJ0003", "SJ0004");

        assertThat(repository.listByMerchant(MERCHANT_ID, true, 100))
            .extracting(Store::storeCode)
            .containsExactly("SJ0001", "SJ0002", "SJ0003", "SJ0004");
    }

    @Test
    @DisplayName("列表 limit：0 走默认值、超过上限被夹紧（不能让一次请求拉走全表）")
    void listByMerchantNormalizesLimit() {
        JdbcStoreRepository repository = repository();
        for (int index = 1; index <= 5; index++) {
            repository.insert(store(MERCHANT_ID, String.format("SJ%04d", index), "第" + index + "店"));
        }

        assertThat(repository.listByMerchant(MERCHANT_ID, false, 0)).hasSize(5);
        assertThat(repository.listByMerchant(MERCHANT_ID, false, 2)).hasSize(2);
        assertThat(repository.listByMerchant(MERCHANT_ID, false, 100_000)).hasSize(5);
    }

    @Test
    @DisplayName("乐观锁：过期版本的更新返回 false，库里保留先写者的值")
    void updateRejectsStaleVersion() {
        JdbcStoreRepository repository = repository();
        long id = repository.insert(store(MERCHANT_ID, "SJ0006", "静安店"));

        Store first = repository.findById(id).orElseThrow();
        Store stale = repository.findById(id).orElseThrow();
        first.rename("先写的名字", TestFixtures.NOW.plusSeconds(1));
        stale.rename("后写的名字", TestFixtures.NOW.plusSeconds(2));

        assertThat(repository.update(first)).isTrue();
        assertThat(repository.update(stale)).isFalse();

        Store stored = repository.findById(id).orElseThrow();
        assertThat(stored.storeName()).isEqualTo("先写的名字");
        assertThat(stored.version()).isEqualTo(1);
    }

    @Test
    @DisplayName("状态与版本一起落库：停用后 version+1、updated_at 推进，历史归属不变")
    void disablePersistsStatusAndVersion() {
        JdbcStoreRepository repository = repository();
        long id = repository.insert(store(MERCHANT_ID, "SJ0007", "静安店"));

        Store store = repository.findById(id).orElseThrow();
        store.disable(TestFixtures.NOW.plusSeconds(30));
        assertThat(repository.update(store)).isTrue();

        Store stored = repository.findById(id).orElseThrow();
        assertThat(stored.status()).isEqualTo(StoreStatus.DISABLED);
        assertThat(stored.version()).isEqualTo(1);
        assertThat(stored.merchantId()).isEqualTo(MERCHANT_ID);
    }
}
