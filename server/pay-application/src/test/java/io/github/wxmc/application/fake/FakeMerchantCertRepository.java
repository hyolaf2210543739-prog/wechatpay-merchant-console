package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.MerchantCertRepository;
import io.github.wxmc.domain.merchant.MerchantCert;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 内存证书仓储。同一商户同时只有一张 ACTIVE 由服务层保证，这里如实按状态过滤。
 */
public final class FakeMerchantCertRepository implements MerchantCertRepository {

    private final Map<Long, MerchantCert> byId = new LinkedHashMap<>();
    private final CallLog log;
    private long sequence;
    private long lastInsertedId;

    public FakeMerchantCertRepository() {
        this(new CallLog());
    }

    public FakeMerchantCertRepository(CallLog log) {
        this.log = log;
    }

    @Override
    public long insert(MerchantCert cert) {
        long id = cert.id() != 0 ? cert.id() : ++sequence;
        sequence = Math.max(sequence, id);
        byId.put(id, cert);
        lastInsertedId = id;
        log.record("cert.insert:" + cert.serialNo());
        return id;
    }

    @Override
    public boolean update(MerchantCert cert) {
        // 领域对象不提供 assignId，写入时按对象身份找回原主键，避免同一张证书在表里出现两行
        byId.put(keyOf(cert), cert);
        log.record("cert.update:" + cert.serialNo() + ":" + cert.status());
        return true;
    }

    private long keyOf(MerchantCert cert) {
        for (Map.Entry<Long, MerchantCert> entry : byId.entrySet()) {
            if (entry.getValue() == cert) {
                return entry.getKey();
            }
        }
        return cert.id();
    }

    @Override
    public Optional<MerchantCert> findById(long id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public Optional<MerchantCert> findActiveByMerchant(long merchantId) {
        return byId.values().stream()
            .filter(cert -> cert.merchantId() == merchantId)
            .filter(cert -> cert.status() == MerchantCert.CertStatus.ACTIVE)
            .findFirst();
    }

    @Override
    public List<MerchantCert> listByMerchant(long merchantId, boolean includeRetired) {
        return byId.values().stream()
            .filter(cert -> cert.merchantId() == merchantId)
            .filter(cert -> includeRetired || cert.status() != MerchantCert.CertStatus.RETIRED)
            .toList();
    }

    @Override
    public List<MerchantCert> findExpiringBefore(Instant deadline) {
        return byId.values().stream()
            .filter(cert -> cert.status() == MerchantCert.CertStatus.ACTIVE
                || cert.status() == MerchantCert.CertStatus.ROTATING)
            .filter(cert -> !cert.notAfter().isAfter(deadline))
            .toList();
    }

    @Override
    public List<MerchantCert> findRotatingBefore(Instant deadline) {
        // 领域侧没有单独的 rotatedAt 字段，Fake 用 createdAt 作为"进入并存期"的代理时间
        return byId.values().stream()
            .filter(cert -> cert.status() == MerchantCert.CertStatus.ROTATING)
            .filter(cert -> cert.createdAt().isBefore(deadline))
            .toList();
    }

    /** 领域对象不提供 assignId，测试里靠这个拿"刚插入那条"的主键。 */
    public long lastInsertedId() {
        return lastInsertedId;
    }

    public CallLog log() {
        return log;
    }

    public Map<Long, MerchantCert> all() {
        return Map.copyOf(byId);
    }
}
