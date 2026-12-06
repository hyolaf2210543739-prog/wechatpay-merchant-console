package io.github.wxmc.application;

import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.fake.FakeAuditLogRepository;
import io.github.wxmc.application.service.AuditService;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditRecord;

/**
 * 面向"端口契约"测试的小工具（避免在端口测试里复制一整套夹具）。
 */
public final class ServiceFixtureSupport {

    private ServiceFixtureSupport() {
    }

    /** 两条审计记录：一条 LOGIN、一条 LOGOUT，时间落在同一分钟内。 */
    public static FakeAuditLogRepository auditRepositoryWithTwoRecords() {
        FakeAuditLogRepository repository = new FakeAuditLogRepository();
        AuditService audit = new AuditService(repository, new com.fasterxml.jackson.databind.ObjectMapper());
        AuditContext context = new AuditContext("trace-port", AuditRecord.ActorType.USER, "u1", "10.0.0.1",
            "JUnit");
        audit.success(context, AuditAction.LOGIN, "USER", "u1", null, null);
        audit.success(context, AuditAction.LOGOUT, "USER", "u1", null, null);
        return repository;
    }
}
