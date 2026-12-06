package io.github.wxmc.application.support;

import io.github.wxmc.application.port.IdempotencyStore;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.time.Duration;
import java.util.Optional;

/**
 * 写接口幂等编排（企划书 8 / 11.7）。
 *
 * <p>语义：同 key + 同指纹 → 直接返回首次结果；同 key + 不同指纹 → 409 冲突（防止前端复用 key 发不同请求）；
 * 首次执行失败 → 释放占位，允许用同 key 重试。</p>
 */
public class IdempotencyService {

    private static final Duration TTL = Duration.ofHours(24);

    private final IdempotencyStore store;

    public IdempotencyService(IdempotencyStore store) {
        this.store = store;
    }

    /**
     * 占位。返回已有响应表示这是重复请求。
     */
    public Optional<IdempotencyStore.StoredResponse> begin(String idempotencyKey, String fingerprint) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        Optional<IdempotencyStore.StoredResponse> existing = store.tryReserve(idempotencyKey, fingerprint, TTL);
        existing.ifPresent(response -> {
            if (!fingerprint.equals(response.fingerprint())) {
                throw new DomainException(ErrorCodes.IDEMPOTENCY_CONFLICT,
                    "同一 Idempotency-Key 被用于不同的请求内容");
            }
        });
        return existing;
    }

    public void complete(String idempotencyKey, String fingerprint, int status, String bodyJson) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return;
        }
        store.saveResponse(idempotencyKey, new IdempotencyStore.StoredResponse(fingerprint, status, bodyJson), TTL);
    }

    public void abort(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return;
        }
        store.release(idempotencyKey);
    }
}
