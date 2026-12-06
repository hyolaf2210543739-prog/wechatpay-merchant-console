package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.domain.merchant.MerchantCert;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcMerchantCertRepository} 集成测试。
 *
 * <p>证书表的三个密文部件（密文 / 被包裹的 DEK / kek_id）必须分列存放：
 * 这样轮换 KEK 时只重写 wrapped_dek，不必解密并重写全部私钥。</p>
 */
class MerchantCertRepositoryTest extends RepositoryTestSupport {

    private static final long MERCHANT_ID = 4001L;

    private JdbcMerchantCertRepository repository() {
        return new JdbcMerchantCertRepository(db.dataSource(), TestFixtures.FIXED_CLOCK);
    }

    @Test
    @DisplayName("插入与读取：密文三部件分列存储，生命周期字段往返一致")
    void insertStoresSealedPartsSeparately() {
        JdbcMerchantCertRepository repository = repository();
        MerchantCert cert = TestFixtures.cert(MERCHANT_ID, "SERIAL-0001");

        long id = repository.insert(cert);

        assertThat(id).isPositive();
        assertThat(db.jdbc().queryForObject("SELECT kek_id FROM merchant_cert WHERE id = ?", String.class, id))
            .isEqualTo("kek-v1");
        assertThat(db.jdbc().queryForObject("SELECT wrapped_dek FROM merchant_cert WHERE id = ?", String.class, id))
            .isNotBlank();
        MerchantCert loaded = repository.findById(id).orElseThrow();
        assertThat(loaded.serialNo()).isEqualTo("SERIAL-0001");
        assertThat(loaded.status()).isEqualTo(MerchantCert.CertStatus.ACTIVE);
        assertThat(loaded.privateKeySecret().kekId()).isEqualTo("kek-v1");
        assertThat(cipher.open(loaded.privateKeySecret())).isEqualTo("private-key-of-SERIAL-0001");
        assertThat(loaded.notAfter()).isEqualTo(TestFixtures.NOW.plus(Duration.ofDays(364)));
    }

    @Test
    @DisplayName("当前签名证书：每商户取最新一张 ACTIVE")
    void findsActiveCertificate() {
        JdbcMerchantCertRepository repository = repository();
        repository.insert(TestFixtures.cert(MERCHANT_ID, "SERIAL-0001"));
        long latestId = repository.insert(TestFixtures.cert(MERCHANT_ID, "SERIAL-0002"));
        repository.insert(TestFixtures.cert(9999L, "OTHER-SERIAL"));

        assertThat(repository.findActiveByMerchant(MERCHANT_ID)).map(MerchantCert::id).contains(latestId);
        assertThat(repository.findActiveByMerchant(8888L)).isEmpty();
    }

    @Test
    @DisplayName("列表：默认不含已退役证书，includeRetired=true 时全部返回")
    void listsByMerchantRespectingRetired() {
        JdbcMerchantCertRepository repository = repository();
        MerchantCert active = TestFixtures.cert(MERCHANT_ID, "SERIAL-0010");
        repository.insert(active);
        MerchantCert rotating = TestFixtures.cert(MERCHANT_ID, "SERIAL-0011");
        rotating.beginRotation();
        rotating.retire(TestFixtures.NOW);
        repository.insert(rotating);

        assertThat(repository.listByMerchant(MERCHANT_ID, false)).extracting(MerchantCert::serialNo)
            .containsExactly("SERIAL-0010");
        assertThat(repository.listByMerchant(MERCHANT_ID, true)).hasSize(2);
    }

    @Test
    @DisplayName("到期扫描与轮换退役扫描：按有效期阈值筛选")
    void scansExpiringAndRotatingCertificates() {
        JdbcMerchantCertRepository repository = repository();
        MerchantCert soon = MerchantCert.builder()
            .merchantId(MERCHANT_ID)
            .serialNo("SERIAL-0020")
            .privateKeySecret(TestFixtures.sealed("soon-expiring-key"))
            .notBefore(TestFixtures.NOW.minus(Duration.ofDays(300)))
            .notAfter(TestFixtures.NOW.plus(Duration.ofDays(7)))
            .createdAt(TestFixtures.NOW)
            .build();
        long soonId = repository.insert(soon);
        MerchantCert later = MerchantCert.builder()
            .merchantId(MERCHANT_ID)
            .serialNo("SERIAL-0021")
            .privateKeySecret(TestFixtures.sealed("another-key"))
            .notBefore(TestFixtures.NOW.minus(Duration.ofDays(1)))
            .notAfter(TestFixtures.NOW.plus(Duration.ofDays(300)))
            .createdAt(TestFixtures.NOW)
            .build();
        long laterId = repository.insert(later);

        List<MerchantCert> expiring = repository.findExpiringBefore(TestFixtures.NOW.plus(Duration.ofDays(30)));
        assertThat(expiring).extracting(MerchantCert::id).containsExactly(soonId);
        assertThat(repository.findExpiringBefore(TestFixtures.NOW.plus(Duration.ofDays(400))))
            .extracting(MerchantCert::id).containsExactly(soonId, laterId);

        MerchantCert rotating = repository.findById(laterId).orElseThrow();
        rotating.beginRotation();
        assertThat(repository.update(rotating)).isTrue();
        assertThat(repository.findRotatingBefore(TestFixtures.NOW.plus(Duration.ofDays(400))))
            .extracting(MerchantCert::id).containsExactly(laterId);
    }

    @Test
    @DisplayName("状态迁移持久化：退役后状态与 retired_at 一起落库")
    void updatePersistsRetirement() {
        JdbcMerchantCertRepository repository = repository();
        MerchantCert cert = TestFixtures.cert(MERCHANT_ID, "SERIAL-0030");
        long id = repository.insert(cert);

        MerchantCert loaded = repository.findById(id).orElseThrow();
        loaded.retire(TestFixtures.NOW.plusSeconds(5));
        assertThat(repository.update(loaded)).isTrue();

        MerchantCert stored = repository.findById(id).orElseThrow();
        assertThat(stored.status()).isEqualTo(MerchantCert.CertStatus.RETIRED);
        assertThat(stored.retiredAt()).isEqualTo(TestFixtures.NOW.plusSeconds(5));
    }
}
