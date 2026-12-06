package io.github.wxmc.domain.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.domain.common.DomainException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AuditHasherTest {

    private static final Instant NOW = Instant.parse("2026-12-06T03:00:00Z");

    private static AuditRecord rec(long id, String actorId, AuditAction action, String prevHash) {
        return new AuditRecord(id, "trace-1", AuditRecord.ActorType.USER, actorId, action,
            "ORDER", "1001", "{\"status\":\"PAYING\"}", "{\"status\":\"PAID\"}",
            "10.0.0.1", "UA/1.0", AuditResult.SUCCESS, NOW.plusSeconds(id), prevHash, "");
    }

    private static AuditRecord chained(long id, String prevHash) {
        AuditRecord draft = rec(id, "7", AuditAction.REFUND_CREATE, prevHash);
        String effectivePrev = prevHash == null ? AuditHasher.GENESIS_HASH : prevHash;
        return new AuditRecord(draft.id(), draft.traceId(), draft.actorType(), draft.actorId(), draft.action(),
            draft.resourceType(), draft.resourceId(), draft.beforeJson(), draft.afterJson(), draft.ip(),
            draft.userAgent(), draft.result(), draft.createdAt(), prevHash, AuditHasher.computeHash(effectivePrev, draft));
    }

    @Test
    @DisplayName("规范化 JSON：字段顺序固定、转义正确、null 为字面量")
    void canonicalJsonIsDeterministic() {
        String json = AuditHasher.canonicalJson(rec(1L, "7", AuditAction.LOGIN, null));
        assertThat(json).startsWith("{\"trace_id\":\"trace-1\",\"actor_type\":\"USER\",\"actor_id\":\"7\",")
            .contains("\"action\":\"LOGIN\"")
            .endsWith("\"created_at\":\"2026-12-06T03:00:01Z\"}");

        AuditRecord withQuotes = new AuditRecord(1L, "t\"r", AuditRecord.ActorType.SYSTEM, "sys",
            AuditAction.CONFIG_CHANGE, "CONFIG", null, null, null, null, null, AuditResult.FAIL, NOW, null, "h");
        String escaped = AuditHasher.canonicalJson(withQuotes);
        assertThat(escaped).contains("\"trace_id\":\"t\\\"r\"")
            .contains("\"before_json\":null")
            .contains("\"resource_id\":null");
    }

    @Test
    @DisplayName("链式哈希：同输入同输出，改一个字节即不可复算")
    void chainIntegrity() {
        AuditRecord first = chained(1L, null);
        AuditRecord second = chained(2L, first.hash());
        assertThat(first.prevHash()).isNull();
        assertThat(first.hash()).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(second.hash()).isEqualTo(AuditHasher.computeHash(first.hash(), rec(2L, "7", AuditAction.REFUND_CREATE, null)));

        AuditHasher.ChainVerification ok = AuditHasher.verify(List.of(first, second));
        assertThat(ok.valid()).isTrue();
        assertThat(ok.checkedCount()).isEqualTo(2);

        AuditRecord tampered = new AuditRecord(second.id(), second.traceId(), second.actorType(), second.actorId(),
            second.action(), second.resourceType(), second.resourceId(),
            second.beforeJson(), "{\"status\":\"REFUNDED\"}", second.ip(), second.userAgent(),
            second.result(), second.createdAt(), second.prevHash(), second.hash());
        AuditHasher.ChainVerification broken = AuditHasher.verify(List.of(first, tampered));
        assertThat(broken.valid()).isFalse();
        assertThat(broken.brokenIndex()).isEqualTo(1);
        assertThatThrownBy(broken::requireValid).isInstanceOf(DomainException.class)
            .hasMessageContaining("审计哈希链断裂");
    }

    @Test
    @DisplayName("链断裂检测：prev_hash 不连续（有记录被删除）")
    void detectsDeletedRecord() {
        AuditRecord first = chained(1L, null);
        AuditRecord third = chained(3L, "ffff");
        AuditHasher.ChainVerification broken = AuditHasher.verify(List.of(first, third));
        assertThat(broken.valid()).isFalse();
        assertThat(broken.reason()).contains("prev_hash 不连续");
    }

    @Test
    @DisplayName("空链视为完整；SHA-256 十六进制输出正确")
    void emptyChainAndSha() {
        assertThat(AuditHasher.verify(List.of()).valid()).isTrue();
        assertThat(AuditHasher.verify(null).valid()).isTrue();
        assertThat(AuditHasher.sha256Hex("abc"))
            .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    @DisplayName("时间截断到毫秒：纳秒差异不会让哈希变化（DATETIME(3) 存不下纳秒）")
    void nanosecondPrecisionDoesNotBreakHash() {
        Instant base = Instant.parse("2026-12-06T03:00:00.123Z");
        AuditRecord first = new AuditRecord(1L, "t", AuditRecord.ActorType.USER, "u", AuditAction.LOGIN,
            "USER", "1", null, null, null, null, AuditResult.SUCCESS, base, null, "hash");
        AuditRecord withNanos = new AuditRecord(1L, "t", AuditRecord.ActorType.USER, "u", AuditAction.LOGIN,
            "USER", "1", null, null, null, null, AuditResult.SUCCESS,
            base.plusNanos(987_654), null, "hash");
        assertThat(AuditHasher.canonicalJson(first)).isEqualTo(AuditHasher.canonicalJson(withNanos));
        assertThat(AuditHasher.computeHash(null, first)).isEqualTo(AuditHasher.computeHash(null, withNanos));
    }

    @Test
    @DisplayName("长链（1000 条）自校验通过，性能可接受")
    void longChainVerifies() {
        List<AuditRecord> records = new ArrayList<>();
        String prev = null;
        for (int i = 0; i < 1000; i++) {
            AuditRecord record = chained(i, prev);
            records.add(record);
            prev = record.hash();
        }
        AuditHasher.ChainVerification verification = AuditHasher.verify(records);
        assertThat(verification.valid()).isTrue();
        assertThat(verification.checkedCount()).isEqualTo(1000);
    }
}
