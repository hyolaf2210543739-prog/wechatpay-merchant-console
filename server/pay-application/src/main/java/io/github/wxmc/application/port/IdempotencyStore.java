package io.github.wxmc.application.port;

import java.time.Duration;
import java.util.Optional;

/**
 * 幂等存储端口（企划书 8 / 11.7：{@code Idempotency-Key} 24h 内同 key 返回首次结果）。
 */
public interface IdempotencyStore {

    /**
     * 尝试占位。
     *
     * @return 已存在的响应（表示重复请求）；空表示占位成功，可以继续执行
     */
    Optional<StoredResponse> tryReserve(String key, String requestFingerprint, Duration ttl);

    /** 执行成功后保存响应。 */
    void saveResponse(String key, StoredResponse response, Duration ttl);

    /** 执行失败时释放占位（允许调用方用同 key 重试）。 */
    void release(String key);

    /**
     * 已保存的响应。
     *
     * @param fingerprint 请求指纹（方法+路径+body 哈希），用于识别"同 key 不同请求"
     * @param status      HTTP 状态
     * @param bodyJson    响应体
     */
    record StoredResponse(String fingerprint, int status, String bodyJson) {
    }
}
