package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.AuditLogRepository;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.audit.AuditRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 内存审计仓储：忠实实现"只追加 + 哈希链自动补链"。
 *
 * <p>链必须真的算出来，否则"审计链是否被篡改"这条不变式在测试里根本不存在。</p>
 */
public final class FakeAuditLogRepository implements AuditLogRepository {

    private final List<AuditRecord> records = new ArrayList<>();
    private long sequence;

    @Override
    public AuditRecord append(AuditAppendix appendix) {
        String prevHash = records.isEmpty() ? AuditHasher.GENESIS_HASH : records.get(records.size() - 1).hash();
        AuditRecord draft = new AuditRecord(++sequence, appendix.traceId(), appendix.actorType(), appendix.actorId(),
            appendix.action(), appendix.resourceType(), appendix.resourceId(), appendix.beforeJson(),
            appendix.afterJson(), appendix.ip(), appendix.userAgent(), appendix.result(), appendix.createdAt(),
            prevHash, AuditHasher.GENESIS_HASH);
        AuditRecord stored = new AuditRecord(draft.id(), draft.traceId(), draft.actorType(), draft.actorId(),
            draft.action(), draft.resourceType(), draft.resourceId(), draft.beforeJson(), draft.afterJson(),
            draft.ip(), draft.userAgent(), draft.result(), draft.createdAt(), prevHash,
            AuditHasher.computeHash(prevHash, draft));
        records.add(stored);
        return stored;
    }

    @Override
    public Optional<AuditRecord> findLatest() {
        return records.isEmpty() ? Optional.empty() : Optional.of(records.get(records.size() - 1));
    }

    @Override
    public List<AuditRecord> findBetween(Instant fromInclusive, Instant toExclusive, int limit) {
        return records.stream()
            .filter(record -> !record.createdAt().isBefore(fromInclusive) && record.createdAt().isBefore(toExclusive))
            .limit(limit)
            .toList();
    }

    @Override
    public CursorPage<AuditRecord> search(AuditQuery query) {
        List<AuditRecord> matched = records.stream()
            .filter(record -> query.actorId() == null || query.actorId().equals(record.actorId()))
            .filter(record -> query.action() == null || query.action() == record.action())
            .filter(record -> query.resourceType() == null || query.resourceType().equals(record.resourceType()))
            .filter(record -> query.resourceId() == null || query.resourceId().equals(record.resourceId()))
            .filter(record -> query.from() == null || !record.createdAt().isBefore(query.from()))
            .filter(record -> query.to() == null || record.createdAt().isBefore(query.to()))
            .limit(query.limit() <= 0 ? 20 : query.limit())
            .toList();
        return new CursorPage<>(matched, null);
    }

    @Override
    public AuditHasher.ChainVerification verifyChain(Instant fromInclusive, Instant toExclusive) {
        return AuditHasher.verify(findBetween(fromInclusive, toExclusive, Integer.MAX_VALUE));
    }

    public List<AuditRecord> records() {
        return List.copyOf(records);
    }

    /** 故意破坏链，用于验证"每日链校验必须发现断链"。 */
    public void tamperLatestAfterJson(String tamperedJson) {
        if (records.isEmpty()) {
            throw new IllegalStateException("没有审计记录可篡改");
        }
        AuditRecord last = records.remove(records.size() - 1);
        records.add(new AuditRecord(last.id(), last.traceId(), last.actorType(), last.actorId(), last.action(),
            last.resourceType(), last.resourceId(), last.beforeJson(), tamperedJson, last.ip(), last.userAgent(),
            last.result(), last.createdAt(), last.prevHash(), last.hash()));
    }
}
