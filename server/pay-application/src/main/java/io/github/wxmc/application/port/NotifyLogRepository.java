package io.github.wxmc.application.port;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 回调报文留痕端口（{@code notify_log}）。
 *
 * <p>四道闸之第 2 道（回调幂等）落在 {@link #insertIfAbsent}：
 * 唯一键冲突即表示重复推送，直接返回 200，不进入业务处理。</p>
 */
public interface NotifyLogRepository {

    /**
     * 幂等写入。
     *
     * @return 新写入的日志 ID；若去重键已存在则返回空
     */
    Optional<Long> insertIfAbsent(NotifyLogRecord record);

    void markProcessed(long id, String result, Instant processedAt);

    Optional<NotifyLogRecord> findById(long id);

    /** 待处理（已落库未处理成功）的回调，用于队列重放。 */
    List<NotifyLogRecord> findPending(Instant before, int limit);

    /** 当日验签/处理失败率统计（监控指标 callback_fail_rate）。 */
    long countByResult(String result, Instant fromInclusive, Instant toExclusive);

    /**
     * 回调日志（原始报文密文 + 解密明文 + 验签结果）。
     *
     * @param dedupKey  去重键：{@code eventType + ":" + outTradeNo + ":" + resourceId}
     * @param signature 请求头签名
     * @param rawBody   原始密文报文（落库前再加密）
     */
    record NotifyLogRecord(
        long id,
        String traceId,
        long merchantId,
        String dedupKey,
        String eventType,
        String outTradeNo,
        String transactionId,
        String signature,
        String rawBody,
        String decryptedBody,
        boolean signatureValid,
        String processResult,
        int retryCount,
        long costMillis,
        Instant receivedAt,
        Instant processedAt
    ) {
    }
}
