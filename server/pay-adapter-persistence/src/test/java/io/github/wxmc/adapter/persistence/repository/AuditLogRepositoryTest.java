package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.application.port.AuditLogRepository;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.audit.AuditRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcAuditLogRepository} 集成测试（哈希链）。
 *
 * <p>审计表的证明力只有两种状态：能校验通过，或者明确报出"第几条开始不对"。
 * 因此这里的用例既覆盖"正常链"，也覆盖"被篡改"与"被删行"两种断链，
 * 并验证并发追加不会分叉（企划书 13.5）。</p>
 */
class AuditLogRepositoryTest extends RepositoryTestSupport {

    private static final Instant WINDOW_START = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant WINDOW_END = Instant.parse("2026-12-31T00:00:00Z");

    private JdbcAuditLogRepository repository() {
        return new JdbcAuditLogRepository(db.dataSource(), TestFixtures.FIXED_CLOCK);
    }

    private long append(JdbcAuditLogRepository repository, String actor, Instant at) {
        return repository.append(TestFixtures.audit(actor, AuditAction.REFUND_CREATE, at)).id();
    }

    @Test
    @DisplayName("追加：自动补链、推进链尾，整链可校验通过")
    void appendBuildsValidChain() {
        JdbcAuditLogRepository repository = repository();
        long firstId = append(repository, "user-1", TestFixtures.NOW);
        long secondId = append(repository, "user-2", TestFixtures.NOW.plusSeconds(1));

        List<AuditRecord> records = repository.findBetween(WINDOW_START, WINDOW_END, 100);
        assertThat(records).extracting(AuditRecord::id).containsExactly(firstId, secondId);
        assertThat(records.get(0).prevHash()).isEqualTo(AuditHasher.GENESIS_HASH);
        assertThat(records.get(1).prevHash()).isEqualTo(records.get(0).hash());
        assertThat(repository.findLatest().orElseThrow().id()).isEqualTo(secondId);
        assertThat(db.jdbc().queryForObject("SELECT last_hash FROM audit_chain_head WHERE id = 1", String.class))
            .as("链尾指针必须推进到最后一条的 hash")
            .isEqualTo(records.get(1).hash());

        AuditHasher.ChainVerification verification = repository.verifyChain(WINDOW_START, WINDOW_END);
        assertThat(verification.valid()).isTrue();
        assertThat(verification.checkedCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("断链检测：记录内容被改动时校验失败并指出下标")
    void verifyChainDetectsTampering() {
        JdbcAuditLogRepository repository = repository();
        append(repository, "user-1", TestFixtures.NOW);
        long secondId = append(repository, "user-2", TestFixtures.NOW.plusSeconds(1));
        append(repository, "user-3", TestFixtures.NOW.plusSeconds(2));

        db.jdbc().update("UPDATE audit_log SET after_json = ? WHERE id = ?",
            "{\"status\":\"REFUNDED\"}", secondId);

        AuditHasher.ChainVerification verification = repository.verifyChain(WINDOW_START, WINDOW_END);
        assertThat(verification.valid()).isFalse();
        assertThat(verification.brokenIndex()).isEqualTo(1);
        assertThat(verification.reason()).contains("哈希不可复算");
    }

    @Test
    @DisplayName("断链检测：中间记录被删除时 prev_hash 不连续")
    void verifyChainDetectsDeletion() {
        JdbcAuditLogRepository repository = repository();
        append(repository, "user-1", TestFixtures.NOW);
        long secondId = append(repository, "user-2", TestFixtures.NOW.plusSeconds(1));
        append(repository, "user-3", TestFixtures.NOW.plusSeconds(2));

        db.jdbc().update("DELETE FROM audit_log WHERE id = ?", secondId);

        AuditHasher.ChainVerification verification = repository.verifyChain(WINDOW_START, WINDOW_END);
        assertThat(verification.valid()).isFalse();
        assertThat(verification.reason()).contains("prev_hash 不连续");
    }

    @Test
    @DisplayName("窗口校验：非链首窗口也能发现篡改（用窗口外锚点衔接）")
    void verifyChainWorksForNonGenesisWindow() {
        JdbcAuditLogRepository repository = repository();
        append(repository, "user-1", TestFixtures.NOW);
        long secondId = append(repository, "user-2", TestFixtures.NOW.plusSeconds(60));
        append(repository, "user-3", TestFixtures.NOW.plusSeconds(120));

        Instant fromSecond = TestFixtures.NOW.plusSeconds(30);
        assertThat(repository.verifyChain(fromSecond, WINDOW_END).valid()).isTrue();

        db.jdbc().update("UPDATE audit_log SET ip = ? WHERE id = ?", "10.9.9.9", secondId);
        AuditHasher.ChainVerification broken = repository.verifyChain(fromSecond, WINDOW_END);
        assertThat(broken.valid()).isFalse();
        assertThat(broken.brokenIndex()).isZero();
    }

    @Test
    @DisplayName("检索：按操作者/动作过滤 + 游标翻页")
    void searchFiltersAndPages() {
        JdbcAuditLogRepository repository = repository();
        append(repository, "user-1", TestFixtures.NOW);
        append(repository, "user-1", TestFixtures.NOW.plusSeconds(1));
        append(repository, "user-2", TestFixtures.NOW.plusSeconds(2));

        CursorPage<AuditRecord> filtered = repository.search(new AuditLogRepository.AuditQuery(
            "user-1", null, null, null, null, null, null, 10));
        assertThat(filtered.items()).hasSize(2);

        CursorPage<AuditRecord> firstPage = repository.search(new AuditLogRepository.AuditQuery(
            null, AuditAction.REFUND_CREATE, null, null, null, null, null, 2));
        assertThat(firstPage.items()).hasSize(2);
        assertThat(firstPage.nextCursor()).isNotNull();
        CursorPage<AuditRecord> secondPage = repository.search(new AuditLogRepository.AuditQuery(
            null, AuditAction.REFUND_CREATE, null, null, null, null, firstPage.nextCursor(), 2));
        assertThat(secondPage.items()).hasSize(1);
        assertThat(secondPage.nextCursor()).isNull();
        assertThat(repository.search(new AuditLogRepository.AuditQuery(
            null, AuditAction.CONFIG_CHANGE, null, null, null, null, null, 10)).items()).isEmpty();
    }

    @Test
    @DisplayName("空窗口校验通过；无事务上下文时单线程追加依然可用")
    void emptyWindowAndNonTransactionalAppend() {
        JdbcAuditLogRepository repository = repository();
        assertThat(repository.verifyChain(WINDOW_START, WINDOW_END).valid()).isTrue();
        assertThat(repository.findLatest()).isEmpty();

        long id = append(repository, "user-1", TestFixtures.NOW);
        assertThat(id).isPositive();
        assertThat(repository.findLatest().orElseThrow().id()).isEqualTo(id);
    }

    @Test
    @DisplayName("并发追加：多线程写入不会让链分叉")
    void concurrentAppendsKeepChainLinear() throws Exception {
        JdbcAuditLogRepository repository = repository();
        int threads = 2;
        int perThread = 3;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> failures = new ArrayList<>();
        try {
            for (int thread = 0; thread < threads; thread++) {
                int threadIndex = thread;
                executor.submit(() -> {
                    try {
                        start.await();
                        for (int index = 0; index < perThread; index++) {
                            Instant at = TestFixtures.NOW.plusSeconds(threadIndex * perThread + index);
                            db.tx().executeWithoutResult(status ->
                                append(repository, "user-" + threadIndex, at));
                        }
                    } catch (Throwable failure) {
                        synchronized (failures) {
                            failures.add(failure);
                        }
                    }
                });
            }
            start.countDown();
        } finally {
            executor.shutdown();
            assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(failures).isEmpty();
        List<AuditRecord> records = repository.findBetween(WINDOW_START, WINDOW_END, 100);
        assertThat(records).hasSize(threads * perThread);
        AuditHasher.ChainVerification verification = repository.verifyChain(WINDOW_START, WINDOW_END);
        assertThat(verification.valid()).as("链尾串行化保证链不分叉: %s", verification.reason()).isTrue();
        assertThat(repository.verifyChain(TestFixtures.NOW.minus(Duration.ofDays(1)),
            TestFixtures.NOW.plus(Duration.ofDays(1))).valid()).isTrue();
    }
}
