package io.github.wxmc.application.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.port.AuditLogRepository;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.audit.AuditRecord;
import io.github.wxmc.domain.audit.AuditResult;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.time.Instant;
import java.util.Objects;

/**
 * 审计写入的唯一入口。
 *
 * <p>所有必审事件都必须经过这里，好处是：链路字段、脱敏、失败同样留痕
 * 三件事只需要在一个地方保证（企划书 13.5）。</p>
 */
public class AuditService {

    private final AuditLogRepository repository;
    private final ObjectMapper objectMapper;

    public AuditService(AuditLogRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    public AuditRecord record(AuditContext context, AuditAction action, String resourceType, String resourceId,
                              Object before, Object after, AuditResult result) {
        return repository.append(new AuditLogRepository.AuditAppendix(
            context.traceId(), context.actorType(), context.actorId(), action, resourceType, resourceId,
            toJson(before), toJson(after), context.ip(), context.userAgent(), result,
            Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)));
    }

    public AuditRecord success(AuditContext context, AuditAction action, String resourceType, String resourceId,
                               Object before, Object after) {
        return record(context, action, resourceType, resourceId, before, after, AuditResult.SUCCESS);
    }

    public AuditRecord failure(AuditContext context, AuditAction action, String resourceType, String resourceId,
                               Object before, Object after) {
        return record(context, action, resourceType, resourceId, before, after, AuditResult.FAIL);
    }

    public AuditRecord denied(AuditContext context, AuditAction action, String resourceType, String resourceId,
                              Object before, Object after) {
        return record(context, action, resourceType, resourceId, before, after, AuditResult.DENIED);
    }

    /** 每日链校验任务使用；断链必须 P0 告警。 */
    public AuditHasher.ChainVerification verifyChain(Instant fromInclusive, Instant toExclusive) {
        return repository.verifyChain(fromInclusive, toExclusive);
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String text) {
            return text;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            // 审计不能因为序列化失败而丢失：退化为类型名，至少保留"发生过"
            return "{\"serialization_error\":\"" + value.getClass().getSimpleName() + "\"}";
        } catch (RuntimeException ex) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "审计字段序列化失败");
        }
    }
}
