package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.SealedSecretCodec;
import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.NotifyLogRepository;
import io.github.wxmc.application.port.SecretCipher;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * {@code notify_log} 的 JDBC 实现。
 *
 * <p><b>为什么用"直接插入 + 捕获唯一键冲突"而不是先查后插</b>：回调是并发入口，
 * "先 SELECT 再 INSERT"在两条并发推送之间存在经典的 TOCTOU 窗口，
 * 结果就是两条都判定"不存在"然后一条插入失败、一条成功，或者更糟——
 * 业务处理被执行两次。唯一索引才是唯一可信的仲裁者，所以这里的写法是：
 * 插进去的就是第一笔，插不进去的就是重复推送（四道闸第 2 道）。</p>
 *
 * <p><b>为什么报文要再加密一次</b>：微信推送的 {@code resource} 本身是
 * AEAD 密文，但它随回调日志一起进库后，就变成"一条能长期查阅的敏感数据副本"；
 * 库被拖走时，攻击者能离线反复尝试（对自己无成本）。所以落库前用本系统的
 * {@link SecretCipher} 再包一层，密钥不在同一条数据里。</p>
 */
@Repository
public class JdbcNotifyLogRepository extends AbstractJdbcRepository implements NotifyLogRepository {

    private static final String COLUMNS = "id, trace_id, merchant_id, dedup_key, event_type, out_trade_no, "
        + "transaction_id, signature, raw_body_cipher, decrypted_body, signature_valid, process_result, "
        + "retry_count, cost_millis, received_at, processed_at";

    private static final String INSERT_SQL = "INSERT INTO notify_log (trace_id, merchant_id, dedup_key, event_type, "
        + "out_trade_no, transaction_id, signature, raw_body_cipher, decrypted_body, signature_valid, "
        + "process_result, retry_count, cost_millis, received_at, processed_at) VALUES (:traceId, :merchantId, "
        + ":dedupKey, :eventType, :outTradeNo, :transactionId, :signature, :rawBodyCipher, :decryptedBody, "
        + ":signatureValid, :processResult, :retryCount, :costMillis, :receivedAt, :processedAt)";

    private final SecretCipher secretCipher;

    public JdbcNotifyLogRepository(DataSource dataSource, Clock clock, SecretCipher secretCipher) {
        super(dataSource, clock);
        this.secretCipher = Objects.requireNonNull(secretCipher, "secretCipher");
    }

    @Override
    public Optional<Long> insertIfAbsent(NotifyLogRecord record) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("traceId", record.traceId())
            .addValue("merchantId", record.merchantId())
            .addValue("dedupKey", record.dedupKey())
            .addValue("eventType", record.eventType())
            .addValue("outTradeNo", blankToNull(record.outTradeNo()))
            .addValue("transactionId", blankToNull(record.transactionId()))
            .addValue("signature", record.signature())
            .addValue("rawBodyCipher", seal(record.rawBody()))
            .addValue("decryptedBody", record.decryptedBody())
            .addValue("signatureValid", record.signatureValid() ? 1 : 0)
            .addValue("processResult", record.processResult() == null ? "PENDING" : record.processResult())
            .addValue("retryCount", record.retryCount())
            .addValue("costMillis", record.costMillis())
            .addValue("receivedAt", UtcTimes.toDb(record.receivedAt()))
            .addValue("processedAt", UtcTimes.toDb(record.processedAt()));
        KeyHolder keyHolder = new GeneratedKeyHolder();
        try {
            namedJdbc.update(INSERT_SQL, params, keyHolder, new String[] {"id"});
        } catch (DuplicateKeyException duplicated) {
            // 重复推送：留痕已在第一次完成，这里只告诉调用方"你可以直接返回 200 了"
            return Optional.empty();
        }
        return Optional.of(requireGeneratedId(keyHolder));
    }

    @Override
    public void markProcessed(long id, String result, Instant processedAt) {
        jdbc.update("UPDATE notify_log SET process_result = ?, processed_at = ? WHERE id = ?",
            result, UtcTimes.toDb(processedAt), id);
    }

    @Override
    public Optional<NotifyLogRecord> findById(long id) {
        List<NotifyLogRecord> rows = jdbc.query("SELECT " + COLUMNS + " FROM notify_log WHERE id = ?",
            this::mapRow, id);
        return rows.stream().findFirst();
    }

    @Override
    public List<NotifyLogRecord> findPending(Instant before, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM notify_log WHERE process_result = ? AND received_at < ? "
                + "ORDER BY received_at ASC, id ASC LIMIT ?",
            this::mapRow, "PENDING", UtcTimes.toDb(before), normalizeLimit(limit, 500));
    }

    @Override
    public long countByResult(String result, Instant fromInclusive, Instant toExclusive) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM notify_log WHERE process_result = ? "
                + "AND received_at >= ? AND received_at < ?", Long.class,
            result, UtcTimes.toDb(fromInclusive), UtcTimes.toDb(toExclusive));
        return count == null ? 0L : count;
    }

    private NotifyLogRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new NotifyLogRecord(
            rs.getLong("id"),
            rs.getString("trace_id"),
            rs.getLong("merchant_id"),
            rs.getString("dedup_key"),
            rs.getString("event_type"),
            rs.getString("out_trade_no"),
            rs.getString("transaction_id"),
            rs.getString("signature"),
            open(rs.getBytes("raw_body_cipher")),
            rs.getString("decrypted_body"),
            rs.getBoolean("signature_valid"),
            rs.getString("process_result"),
            rs.getInt("retry_count"),
            rs.getLong("cost_millis"),
            UtcTimes.readInstant(rs, "received_at"),
            UtcTimes.readInstant(rs, "processed_at"));
    }

    private byte[] seal(String plaintext) {
        return plaintext == null ? null : SealedSecretCodec.encode(secretCipher.seal(plaintext));
    }

    private String open(byte[] cipher) {
        return secretCipher.open(SealedSecretCodec.decode(cipher));
    }
}
