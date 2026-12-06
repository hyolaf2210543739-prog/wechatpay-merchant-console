package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.application.port.NotifyLogRepository;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcNotifyLogRepository} 集成测试。
 *
 * <p>重点是回调幂等：同一条推送被重复投递时，第二次必须被唯一索引拦下并返回空，
 * 而不是抛异常（抛异常会被微信当成"处理失败"从而无限重试）。</p>
 */
class NotifyLogRepositoryTest extends RepositoryTestSupport {

    private static final String DEDUP_KEY = "TRANSACTION.SUCCESS:OT20261206200001:4200OT20261206200001";

    private JdbcNotifyLogRepository repository() {
        return new JdbcNotifyLogRepository(db.dataSource(), TestFixtures.FIXED_CLOCK, cipher);
    }

    private NotifyLogRepository.NotifyLogRecord record(String dedupKey, String rawBody) {
        return new NotifyLogRepository.NotifyLogRecord(0L, "0123456789abcdef0123456789abcdef", 3001L, dedupKey,
            "TRANSACTION.SUCCESS", "OT20261206200001", "4200OT20261206200001", "signature-value", rawBody,
            "{\"task\":{\"outTradeNo\":\"OT20261206200001\"},\"raw\":\"{}\"}", true, "PENDING", 0, 42L,
            TestFixtures.NOW, null);
    }

    @Test
    @DisplayName("幂等写入：同一 dedup_key 第二次返回空且不新增行")
    void insertIfAbsentDeduplicatesByDedupKey() {
        JdbcNotifyLogRepository repository = repository();
        Optional<Long> first = repository.insertIfAbsent(record(DEDUP_KEY, "<xml>cipher</xml>"));
        Optional<Long> duplicated = repository.insertIfAbsent(record(DEDUP_KEY, "<xml>cipher</xml>"));

        assertThat(first).isPresent();
        assertThat(duplicated).as("重复推送必须返回空，让调用方直接回 200").isEmpty();
        assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM notify_log", Long.class)).isEqualTo(1L);
    }

    @Test
    @DisplayName("原始报文：落库为密文，读取时还原明文，解密明文原样存取")
    void rawBodyIsEncryptedAtRest() {
        JdbcNotifyLogRepository repository = repository();
        long id = repository.insertIfAbsent(record(DEDUP_KEY, "<xml>resource-cipher</xml>")).orElseThrow();

        byte[] stored = db.jdbc().queryForObject("SELECT raw_body_cipher FROM notify_log WHERE id = ?",
            byte[].class, id);
        assertThat(new String(stored, StandardCharsets.UTF_8)).doesNotContain("resource-cipher");

        NotifyLogRepository.NotifyLogRecord loaded = repository.findById(id).orElseThrow();
        assertThat(loaded.rawBody()).isEqualTo("<xml>resource-cipher</xml>");
        assertThat(loaded.decryptedBody()).contains("\"task\"");
        assertThat(loaded.signatureValid()).isTrue();
        assertThat(loaded.merchantId()).isEqualTo(3001L);
    }

    @Test
    @DisplayName("处理结果与待处理扫描：已处理的回调不再进入重放队列")
    void markProcessedAndFindPending() {
        JdbcNotifyLogRepository repository = repository();
        long pendingId = repository.insertIfAbsent(record(DEDUP_KEY, "body-1")).orElseThrow();
        long processedId = repository.insertIfAbsent(record("OTHER:DEDUP:KEY", "body-2")).orElseThrow();

        repository.markProcessed(processedId, "SUCCESS", TestFixtures.NOW.plusSeconds(1));

        List<NotifyLogRepository.NotifyLogRecord> pending = repository.findPending(
            TestFixtures.NOW.plus(Duration.ofMinutes(1)), 10);
        assertThat(pending).extracting(NotifyLogRepository.NotifyLogRecord::id).containsExactly(pendingId);
        assertThat(repository.findById(processedId).orElseThrow().processResult()).isEqualTo("SUCCESS");
        assertThat(repository.findById(processedId).orElseThrow().processedAt())
            .isEqualTo(TestFixtures.NOW.plusSeconds(1));
        assertThat(repository.findPending(TestFixtures.NOW.minus(Duration.ofMinutes(1)), 10))
            .as("received_at 早于阈值才进入重放队列").isEmpty();
    }

    @Test
    @DisplayName("失败率统计：按处理结果与时间窗口计数")
    void countsByResultWithinWindow() {
        JdbcNotifyLogRepository repository = repository();
        long first = repository.insertIfAbsent(record(DEDUP_KEY, "body-1")).orElseThrow();
        long second = repository.insertIfAbsent(record("KEY:2", "body-2")).orElseThrow();
        repository.markProcessed(first, "FAIL", TestFixtures.NOW);
        repository.markProcessed(second, "SUCCESS", TestFixtures.NOW);

        assertThat(repository.countByResult("FAIL", TestFixtures.NOW.minus(Duration.ofHours(1)),
            TestFixtures.NOW.plus(Duration.ofHours(1)))).isEqualTo(1L);
        assertThat(repository.countByResult("SUCCESS", TestFixtures.NOW.minus(Duration.ofHours(1)),
            TestFixtures.NOW.plus(Duration.ofHours(1)))).isEqualTo(1L);
        assertThat(repository.countByResult("FAIL", TestFixtures.NOW.plus(Duration.ofHours(1)),
            TestFixtures.NOW.plus(Duration.ofHours(2)))).isZero();
    }
}
