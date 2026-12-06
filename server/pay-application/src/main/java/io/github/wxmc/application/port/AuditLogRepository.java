package io.github.wxmc.application.port;

import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.audit.AuditRecord;
import io.github.wxmc.domain.audit.AuditResult;
import java.time.Instant;
import java.util.List;

/**
 * 审计日志端口。
 *
 * <p>实现必须保证：只 INSERT、不 UPDATE/DELETE（应用数据库账号无该权限）；
 * 写入时在事务内读取链尾并计算 {@code prev_hash / hash}。</p>
 */
public interface AuditLogRepository {

    /**
     * 追加一条审计（自动补链）。
     */
    AuditRecord append(AuditAppendix appendix);

    /** 最新一条（链尾）。 */
    java.util.Optional<AuditRecord> findLatest();

    /** 按时间窗口读取（链校验/归档用），按 id 升序。 */
    List<AuditRecord> findBetween(Instant fromInclusive, Instant toExclusive, int limit);

    /** 分页检索（带操作者/动作过滤）。 */
    CursorPage<AuditRecord> search(AuditQuery query);

    /** 全链校验。 */
    AuditHasher.ChainVerification verifyChain(Instant fromInclusive, Instant toExclusive);

    /**
     * 审计条目输入。
     *
     * @param beforeJson 变更前业务字段（禁止包含密钥明文）
     * @param afterJson  变更后业务字段
     */
    record AuditAppendix(
        String traceId,
        AuditRecord.ActorType actorType,
        String actorId,
        AuditAction action,
        String resourceType,
        String resourceId,
        String beforeJson,
        String afterJson,
        String ip,
        String userAgent,
        AuditResult result,
        Instant createdAt
    ) {
    }

    /**
     * 审计检索条件。
     */
    record AuditQuery(
        String actorId,
        AuditAction action,
        String resourceType,
        String resourceId,
        Instant from,
        Instant to,
        String cursor,
        int limit
    ) {
    }
}
