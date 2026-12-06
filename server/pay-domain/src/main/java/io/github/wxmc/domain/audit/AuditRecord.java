package io.github.wxmc.domain.audit;

import java.time.Instant;
import java.util.Objects;

/**
 * 审计记录（{@code audit_log} 表的一行，含哈希链字段）。
 *
 * <p>{@code before_json} / {@code after_json} 只存业务差异字段，
 * 禁止把完整密钥、完整手机号写进审计——审计表是长期留存且 WORM 的。</p>
 */
public record AuditRecord(
    long id,
    String traceId,
    ActorType actorType,
    String actorId,
    AuditAction action,
    String resourceType,
    String resourceId,
    String beforeJson,
    String afterJson,
    String ip,
    String userAgent,
    AuditResult result,
    Instant createdAt,
    String prevHash,
    String hash
) {

    public AuditRecord {
        Objects.requireNonNull(traceId, "traceId");
        Objects.requireNonNull(actorType, "actorType");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(resourceType, "resourceType");
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(hash, "hash");
    }

    /** 操作者类型。 */
    public enum ActorType {
        /** 后台用户。 */
        USER,
        /** 系统任务（对账、查单补偿）。 */
        SYSTEM,
        /** 开放 API 调用方。 */
        API
    }
}
