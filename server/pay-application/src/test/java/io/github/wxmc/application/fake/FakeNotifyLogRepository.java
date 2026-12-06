package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.NotifyLogRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 内存 {@code notify_log} 仓储，忠实实现四道闸第二道：
 * {@code insertIfAbsent} 在去重键已存在时返回空，调用方据此直接回 200。
 */
public final class FakeNotifyLogRepository implements NotifyLogRepository {

    private final Map<Long, NotifyLogRecord> byId = new LinkedHashMap<>();
    private final Set<String> dedupKeys = new LinkedHashSet<>();
    private final CallLog log;
    private long sequence;

    public FakeNotifyLogRepository() {
        this(new CallLog());
    }

    public FakeNotifyLogRepository(CallLog log) {
        this.log = log;
    }

    @Override
    public Optional<Long> insertIfAbsent(NotifyLogRecord record) {
        if (!dedupKeys.add(record.dedupKey())) {
            log.record("notify.duplicate:" + record.dedupKey());
            return Optional.empty();
        }
        long id = ++sequence;
        byId.put(id, withId(record, id));
        log.record("notify.insert:" + record.dedupKey());
        return Optional.of(id);
    }

    @Override
    public void markProcessed(long id, String result, Instant processedAt) {
        NotifyLogRecord record = byId.get(id);
        if (record == null) {
            return;
        }
        byId.put(id, new NotifyLogRecord(record.id(), record.traceId(), record.merchantId(), record.dedupKey(),
            record.eventType(), record.outTradeNo(), record.transactionId(), record.signature(), record.rawBody(),
            record.decryptedBody(), record.signatureValid(), result, record.retryCount(), record.costMillis(),
            record.receivedAt(), processedAt));
        log.record("notify.markProcessed:" + result);
    }

    @Override
    public Optional<NotifyLogRecord> findById(long id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public List<NotifyLogRecord> findPending(Instant before, int limit) {
        return byId.values().stream()
            .filter(record -> "PENDING".equals(record.processResult()))
            .filter(record -> record.receivedAt().isBefore(before))
            .limit(limit)
            .toList();
    }

    @Override
    public long countByResult(String result, Instant fromInclusive, Instant toExclusive) {
        return byId.values().stream()
            .filter(record -> result.equals(record.processResult()))
            .filter(record -> !record.receivedAt().isBefore(fromInclusive))
            .filter(record -> record.receivedAt().isBefore(toExclusive))
            .count();
    }

    private static NotifyLogRecord withId(NotifyLogRecord record, long id) {
        return new NotifyLogRecord(id, record.traceId(), record.merchantId(), record.dedupKey(),
            record.eventType(), record.outTradeNo(), record.transactionId(), record.signature(), record.rawBody(),
            record.decryptedBody(), record.signatureValid(), record.processResult(), record.retryCount(),
            record.costMillis(), record.receivedAt(), record.processedAt());
    }

    public List<NotifyLogRecord> all() {
        return List.copyOf(byId.values());
    }

    public CallLog log() {
        return log;
    }
}
