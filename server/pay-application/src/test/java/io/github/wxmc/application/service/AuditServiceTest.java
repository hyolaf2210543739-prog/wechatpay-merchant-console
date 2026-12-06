package io.github.wxmc.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.wxmc.application.TestErrors;
import io.github.wxmc.application.dto.AuditContext;
import io.github.wxmc.application.fake.FakeAuditLogRepository;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.audit.AuditRecord;
import io.github.wxmc.domain.audit.AuditResult;
import io.github.wxmc.domain.common.ErrorCodes;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 审计写入的唯一入口（企划书 13.5）。
 *
 * <p>失败也必须留痕：只记录成功操作的审计日志，在出事时等于没有日志。
 * 同时哈希链必须真的连起来，否则"防篡改"只是一句口号。</p>
 */
class AuditServiceTest {

    private static final AuditContext CONTEXT = new AuditContext("trace-audit-1",
        AuditRecord.ActorType.USER, "u1", "10.0.0.1", "JUnit");

    private FakeAuditLogRepository repository;
    private AuditService audit;

    @BeforeEach
    void setUp() {
        repository = new FakeAuditLogRepository();
        audit = new AuditService(repository, new ObjectMapper());
    }

    @Test
    @DisplayName("三种结果都要落库：SUCCESS / FAIL / DENIED（拦截与放行都必须可复盘）")
    void allResultsAreRecorded() {
        audit.success(CONTEXT, AuditAction.REFUND_CREATE, "REFUND_ORDER", "WXRFTEST1", null, Map.of("amount", 1));
        audit.failure(CONTEXT, AuditAction.REFUND_CREATE, "REFUND_ORDER", "WXRFTEST2", null, Map.of("rule", "R1"));
        audit.denied(CONTEXT, AuditAction.REFUND_APPROVE, "REFUND_ORDER", "WXRFTEST3", null,
            Map.of("reason", "self-approve"));

        assertThat(repository.records()).hasSize(3);
        assertThat(repository.records()).extracting(AuditRecord::result)
            .containsExactly(AuditResult.SUCCESS, AuditResult.FAIL, AuditResult.DENIED);
        assertThat(repository.records().get(0).afterJson()).contains("\"amount\":1");
        assertThat(repository.records().get(0).ip()).isEqualTo("10.0.0.1");
        assertThat(repository.records().get(0).userAgent()).isEqualTo("JUnit");
    }

    @Test
    @DisplayName("哈希链：每条 prev_hash 等于上一条 hash，整链可校验（断链即 P0）")
    void recordsFormAVerifiableHashChain() {
        audit.success(CONTEXT, AuditAction.LOGIN, "USER", "u1", null, null);
        audit.success(CONTEXT, AuditAction.LOGOUT, "USER", "u1", null, null);
        audit.success(CONTEXT, AuditAction.PASSWORD_CHANGE, "USER", "u1", null, null);

        var records = repository.records();
        assertThat(records.get(0).prevHash()).isEqualTo(AuditHasher.GENESIS_HASH);
        assertThat(records.get(1).prevHash()).isEqualTo(records.get(0).hash());
        assertThat(records.get(2).prevHash()).isEqualTo(records.get(1).hash());
        assertThat(records.get(2).hash())
            .isEqualTo(AuditHasher.computeHash(records.get(1).hash(), records.get(2)));

        var verification = audit.verifyChain(Instant.EPOCH, Instant.parse("2030-01-01T00:00:00Z"));
        assertThat(verification.valid()).isTrue();
        assertThat(verification.checkedCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("篡改任意一条内容，链校验必须失败并可定位（否则审计表形同虚设）")
    void tamperedRecordBreaksTheChain() {
        audit.success(CONTEXT, AuditAction.LOGIN, "USER", "u1", null, null);
        audit.success(CONTEXT, AuditAction.MERCHANT_DISABLE, "MERCHANT", "MCH000001", null,
            Map.of("status", "DISABLED"));
        repository.tamperLatestAfterJson("{\"status\":\"ACTIVE\"}");

        var verification = audit.verifyChain(Instant.EPOCH, Instant.parse("2030-01-01T00:00:00Z"));

        assertThat(verification.valid()).isFalse();
        assertThat(verification.brokenIndex()).isEqualTo(1);
        assertThat(verification.reason()).contains("哈希");
        TestErrors.assertCode(ErrorCodes.AUDIT_CHAIN_BROKEN, verification::requireValid);
    }

    @Test
    @DisplayName("before/after 序列化：Map 转 JSON，String 原样透传，null 保持 null")
    void serializesBeforeAndAfter() {
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("feeRateBp", 60);
        before.put("status", "ACTIVE");

        AuditRecord record = audit.success(CONTEXT, AuditAction.MERCHANT_UPDATE, "MERCHANT", "MCH000002", before,
            "{\"raw\":true}");

        assertThat(record.beforeJson()).contains("\"feeRateBp\":60").contains("\"status\":\"ACTIVE\"");
        assertThat(record.afterJson()).as("字符串视为已序列化内容，不再包一层引号").isEqualTo("{\"raw\":true}");

        AuditRecord empty = audit.success(CONTEXT, AuditAction.LOGIN, "USER", "u1", null, null);
        assertThat(empty.beforeJson()).isNull();
        assertThat(empty.afterJson()).isNull();
    }

    @Test
    @DisplayName("空链校验视为通过（当天没有审计不代表被篡改）")
    void emptyChainIsValid() {
        var verification = audit.verifyChain(Instant.EPOCH, Instant.parse("2030-01-01T00:00:00Z"));

        assertThat(verification.valid()).isTrue();
        assertThat(verification.checkedCount()).isZero();
    }
}
