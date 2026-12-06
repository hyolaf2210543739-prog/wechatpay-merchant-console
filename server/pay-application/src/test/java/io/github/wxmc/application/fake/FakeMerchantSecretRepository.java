package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.MerchantSecretRepository;
import io.github.wxmc.domain.security.SealedSecret;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 内存商户级密钥仓储：只存密文（端口契约里没有明文出参，Fake 也不该有）。
 */
public final class FakeMerchantSecretRepository implements MerchantSecretRepository {

    private final Map<Long, SealedSecret> apiV3Keys = new LinkedHashMap<>();
    private final Map<Long, SealedSecret> appSecrets = new LinkedHashMap<>();
    private final CallLog log;

    public FakeMerchantSecretRepository() {
        this(new CallLog());
    }

    public FakeMerchantSecretRepository(CallLog log) {
        this.log = log;
    }

    @Override
    public Optional<SealedSecret> findApiV3Key(long merchantId) {
        return Optional.ofNullable(apiV3Keys.get(merchantId));
    }

    @Override
    public Optional<SealedSecret> findAppSecret(long merchantId) {
        return Optional.ofNullable(appSecrets.get(merchantId));
    }

    @Override
    public void saveApiV3Key(long merchantId, SealedSecret sealed) {
        apiV3Keys.put(merchantId, sealed);
        log.record("secret.saveApiV3Key:" + merchantId);
    }

    @Override
    public void saveAppSecret(long merchantId, SealedSecret sealed) {
        appSecrets.put(merchantId, sealed);
        log.record("secret.saveAppSecret:" + merchantId);
    }

    public CallLog log() {
        return log;
    }
}
