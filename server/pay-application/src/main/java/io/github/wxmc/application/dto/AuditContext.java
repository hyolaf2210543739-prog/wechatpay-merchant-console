package io.github.wxmc.application.dto;

import io.github.wxmc.domain.audit.AuditRecord;

/**
 * 一次操作的审计上下文：谁、从哪里、在哪个链路。
 *
 * <p>由 web 适配层从安全上下文与 MDC 中构造，应用层只负责把它写进审计。</p>
 */
public record AuditContext(
    String traceId,
    AuditRecord.ActorType actorType,
    String actorId,
    String ip,
    String userAgent
) {

    public static AuditContext system(String traceId) {
        return new AuditContext(traceId, AuditRecord.ActorType.SYSTEM, "system", "127.0.0.1", "system-task");
    }

    public static AuditContext api(String traceId, String appId, String ip) {
        return new AuditContext(traceId, AuditRecord.ActorType.API, appId, ip, "open-api");
    }
}
