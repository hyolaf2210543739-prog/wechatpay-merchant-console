package io.github.wxmc.domain.merchant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Rate;
import io.github.wxmc.domain.security.SealedSecret;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class MerchantTest {

    private static final Instant NOW = Instant.parse("2026-12-06T03:00:00Z");

    private static Merchant.Builder normal() {
        return Merchant.builder()
            .id(1L)
            .merchantNo("1600000001")
            .name("上海某某餐饮")
            .type(MerchantType.NORMAL)
            .appId("wx1234567890abcdef")
            .createdAt(NOW)
            .feeRateBp(60);
    }

    @Test
    @DisplayName("建单校验：商户号格式、名称必填、费率区间")
    void createValidation() {
        Merchant merchant = normal().build();
        assertThat(merchant.status()).isEqualTo(MerchantStatus.PENDING);
        assertThat(merchant.feeRate().basisPoints()).isEqualTo(60);
        assertThatThrownBy(() -> normal().merchantNo("bad no!").build()).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> normal().name("  ").build()).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> normal().feeRateBp(20000).build()).isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("启用必须已有有效证书，否则 20004")
    void activateRequiresCert() {
        Merchant merchant = normal().build();
        assertThatThrownBy(() -> merchant.activate(false, NOW))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.CERT_EXPIRED);
        merchant.activate(true, NOW);
        assertThat(merchant.status()).isEqualTo(MerchantStatus.ACTIVE);
        assertThat(merchant.canPrepay()).isTrue();
        merchant.activate(true, NOW);
        assertThat(merchant.version()).isEqualTo(1);
    }

    @Test
    @DisplayName("特约商户启用前必须绑定 sub_appid（否则 APPID_MCHID_NOT_MATCH）")
    void subMerchantRequiresSubAppIdBeforeActivation() {
        Merchant sub = Merchant.builder()
            .id(2L)
            .merchantNo("1600000002")
            .name("门店 A")
            .type(MerchantType.SUB_MERCHANT)
            .parentMerchantId(1L)
            .createdAt(NOW)
            .build();
        assertThatThrownBy(() -> sub.activate(true, NOW))
            .isInstanceOf(DomainException.class)
            .extracting(ex -> ((DomainException) ex).code()).isEqualTo(ErrorCodes.MERCHANT_APPID_NOT_BOUND);
        assertThatThrownBy(() -> sub.bindSubAppId("bad-appid", NOW)).isInstanceOf(DomainException.class);
        sub.bindSubAppId("wx0123456789abcdef", NOW);
        assertThat(sub.subAppIdBound()).isTrue();
        sub.activate(true, NOW);
        assertThat(sub.status()).isEqualTo(MerchantStatus.ACTIVE);
    }

    @Test
    @DisplayName("特约商户必须指定父服务商")
    void subMerchantRequiresParent() {
        assertThatThrownBy(() -> Merchant.builder()
            .merchantNo("1600000003").name("孤儿商户").type(MerchantType.SUB_MERCHANT)
            .createdAt(NOW).build())
            .isInstanceOf(DomainException.class)
            .hasMessageContaining("所属服务商");
    }

    @Test
    @DisplayName("停用/过期：不再允许新下单，但可恢复")
    void disableAndExpire() {
        Merchant merchant = normal().build();
        merchant.activate(true, NOW);
        merchant.disable("风控调查", NOW);
        assertThat(merchant.status()).isEqualTo(MerchantStatus.DISABLED);
        assertThat(merchant.canPrepay()).isFalse();
        assertThat(merchant.disabledReason()).isEqualTo("风控调查");
        merchant.disable("重复调用", NOW);
        assertThat(merchant.version()).isEqualTo(2);
        merchant.markExpired("证书过期", NOW);
        assertThat(merchant.status()).isEqualTo(MerchantStatus.EXPIRED);
    }

    @Test
    @DisplayName("证书到期分级提醒：30 天 P2、7 天 P1、1 天 P1、已过期 0")
    void certExpiryLevels() {
        SealedSecret secret = new SealedSecret("cipher", "wrapped", "kek-2026", 1, SealedSecret.ALG_AES_256_GCM);
        MerchantCert fresh = MerchantCert.builder().merchantId(1L).serialNo("SERIAL1")
            .privateKeySecret(secret).notBefore(NOW).notAfter(NOW.plus(Duration.ofDays(365)))
            .createdAt(NOW).build();
        assertThat(fresh.expiryAlertLevel(NOW)).isZero();
        assertThat(fresh.isUsable(NOW)).isTrue();
        assertThat(fresh.isExpiringWithin(NOW, Duration.ofDays(400))).isTrue();

        MerchantCert soon = MerchantCert.builder().merchantId(1L).serialNo("SERIAL2")
            .privateKeySecret(secret).notBefore(NOW).notAfter(NOW.plus(Duration.ofDays(10)))
            .createdAt(NOW).build();
        assertThat(soon.expiryAlertLevel(NOW)).isEqualTo(2);

        MerchantCert urgent = MerchantCert.builder().merchantId(1L).serialNo("SERIAL3")
            .privateKeySecret(secret).notBefore(NOW).notAfter(NOW.plus(Duration.ofHours(20)))
            .createdAt(NOW).build();
        assertThat(urgent.expiryAlertLevel(NOW)).isEqualTo(1);

        MerchantCert expired = MerchantCert.builder().merchantId(1L).serialNo("SERIAL4")
            .privateKeySecret(secret).notBefore(NOW.minus(Duration.ofDays(30))).notAfter(NOW.minusSeconds(1))
            .createdAt(NOW).build();
        assertThat(expired.expiryAlertLevel(NOW)).isZero();
        assertThat(expired.isUsable(NOW)).isFalse();
    }

    @Test
    @DisplayName("证书轮换：ACTIVE → ROTATING → RETIRED，非法起点拒绝")
    void certRotation() {
        SealedSecret secret = new SealedSecret("cipher", "wrapped", "kek", 1, SealedSecret.ALG_AES_256_GCM);
        MerchantCert cert = MerchantCert.builder().merchantId(1L).serialNo("S")
            .privateKeySecret(secret).notBefore(NOW).notAfter(NOW.plus(Duration.ofDays(365)))
            .createdAt(NOW).build();
        cert.beginRotation();
        assertThat(cert.status()).isEqualTo(MerchantCert.CertStatus.ROTATING);
        cert.retire(NOW);
        assertThat(cert.status()).isEqualTo(MerchantCert.CertStatus.RETIRED);
        assertThat(cert.retiredAt()).isEqualTo(NOW);
        cert.retire(NOW.plusSeconds(1));
        assertThatThrownBy(cert::beginRotation).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> MerchantCert.builder().merchantId(1L).serialNo("S2")
            .privateKeySecret(secret).notBefore(NOW).notAfter(NOW.minusSeconds(1)).createdAt(NOW).build())
            .isInstanceOf(DomainException.class);
    }

    @Test
    @DisplayName("SealedSecret 校验：算法白名单、KEK 版本、toString 不泄露密文")
    void sealedSecretRules() {
        SealedSecret secret = new SealedSecret("CIPHERTEXT", "WRAPPED", "kek", 1, SealedSecret.ALG_AES_256_GCM);
        assertThat(secret.toString()).doesNotContain("CIPHERTEXT").contains("len=10");
        assertThatThrownBy(() -> new SealedSecret("c", "w", "k", 1, "RC4")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> new SealedSecret("c", "w", "k", 0, SealedSecret.ALG_AES_256_GCM))
            .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> new SealedSecret(" ", "w", "k", 1, SealedSecret.ALG_AES_256_GCM))
            .isInstanceOf(DomainException.class);
    }
}
