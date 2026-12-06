package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.adapter.persistence.support.CursorCodec;
import io.github.wxmc.adapter.persistence.support.SqlWhere;
import io.github.wxmc.adapter.persistence.support.UtcTimes;
import io.github.wxmc.application.port.AuditLogRepository;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.domain.audit.AuditAction;
import io.github.wxmc.domain.audit.AuditHasher;
import io.github.wxmc.domain.audit.AuditRecord;
import io.github.wxmc.domain.audit.AuditResult;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code audit_log} 的 JDBC 实现（哈希链）。
 *
 * <p><b>并发下的链正确性怎么保证</b>：{@code append} 在一个事务里先
 * {@code SELECT last_hash FROM audit_chain_head WHERE id = 1 FOR UPDATE}，
 * 因此同一时刻只有一个事务能拿到"链尾"，后续的算哈希、插入、推进链尾必须等它提交。
 * 不用"锁 audit_log 最后一行"是因为空表时锁不到行、且间隙锁会与插入互相阻塞。</p>
 *
 * <p><b>为什么哈希必须调用领域层的 {@link AuditHasher} 而不是在这里自己算</b>：
 * 链的可校验性取决于"同样的数据永远序列化成同样的字节"。规范化 JSON 的规则
 * （字段顺序、转义、null 处理）只允许有一份实现，否则日校验任务与写入端一旦分叉，
 * 整条历史链会同时校验失败——那等于把审计表作废。本类只负责"取链尾、落库、推进链尾"。</p>
 *
 * <p><b>只 INSERT 不 UPDATE/DELETE</b>：{@code audit_log} 的应用账号在生产库里没有
 * UPDATE/DELETE 权限（部署脚本 {@code deploy/mysql/grants/01-app-grants.sql}），本类也不提供这两个动作。</p>
 */
@Repository
public class JdbcAuditLogRepository extends AbstractJdbcRepository implements AuditLogRepository {

    /** 单次链校验的最大条数：超过请按天分批，否则一次读 10 万行会把内存与连接池一起拖垮。 */
    private static final int MAX_VERIFY_ROWS = 10_000;

    private static final String COLUMNS = "id, trace_id, actor_type, actor_id, action, resource_type, resource_id, "
        + "before_json, after_json, ip, user_agent, result, created_at, prev_hash, hash";

    private static final String LOCK_HEAD_SQL = "SELECT last_hash FROM audit_chain_head WHERE id = 1 FOR UPDATE";

    private static final String INSERT_SQL = "INSERT INTO audit_log (trace_id, actor_type, actor_id, action, "
        + "resource_type, resource_id, before_json, after_json, ip, user_agent, result, created_at, prev_hash, hash) "
        + "VALUES (:traceId, :actorType, :actorId, :action, :resourceType, :resourceId, :beforeJson, :afterJson, "
        + ":ip, :userAgent, :result, :createdAt, :prevHash, :hash)";

    private static final String UPDATE_HEAD_SQL = "UPDATE audit_chain_head SET last_hash = :hash, "
        + "updated_at = :updatedAt WHERE id = 1";

    public JdbcAuditLogRepository(DataSource dataSource, Clock clock) {
        super(dataSource, clock);
    }

    @Override
    @Transactional
    public AuditRecord append(AuditAppendix appendix) {
        String prevHash = lockHeadAndReadChainTail();
        AuditRecord draft = toRecord(0L, appendix, prevHash, AuditHasher.GENESIS_HASH);
        String hash = AuditHasher.computeHash(prevHash, draft);
        AuditRecord record = toRecord(0L, appendix, prevHash, hash);

        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("traceId", record.traceId())
            .addValue("actorType", record.actorType().name())
            .addValue("actorId", record.actorId())
            .addValue("action", record.action().name())
            .addValue("resourceType", record.resourceType())
            .addValue("resourceId", record.resourceId())
            .addValue("beforeJson", record.beforeJson())
            .addValue("afterJson", record.afterJson())
            .addValue("ip", record.ip())
            .addValue("userAgent", truncate(record.userAgent(), 255))
            .addValue("result", record.result().name())
            .addValue("createdAt", UtcTimes.toDb(record.createdAt()))
            .addValue("prevHash", prevHash)
            .addValue("hash", hash);
        KeyHolder keyHolder = new GeneratedKeyHolder();
        namedJdbc.update(INSERT_SQL, params, keyHolder, new String[] {"id"});
        long id = requireGeneratedId(keyHolder);

        namedJdbc.update(UPDATE_HEAD_SQL, new MapSqlParameterSource()
            .addValue("hash", hash)
            .addValue("updatedAt", UtcTimes.toDb(now())));
        return toRecord(id, appendix, prevHash, hash);
    }

    @Override
    public Optional<AuditRecord> findLatest() {
        List<AuditRecord> rows = jdbc.query("SELECT " + COLUMNS + " FROM audit_log ORDER BY id DESC LIMIT 1",
            this::mapRow);
        return rows.stream().findFirst();
    }

    @Override
    public List<AuditRecord> findBetween(Instant fromInclusive, Instant toExclusive, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM audit_log WHERE created_at >= ? AND created_at < ? "
                + "ORDER BY id ASC LIMIT ?",
            this::mapRow, UtcTimes.toDb(fromInclusive), UtcTimes.toDb(toExclusive), normalizeLimit(limit, 5000));
    }

    @Override
    public CursorPage<AuditRecord> search(AuditQuery query) {
        int limit = CursorCodec.normalizeLimit(query.limit());
        SqlWhere where = SqlWhere.create()
            .andEq("actor_id", "actorId", blankToNull(query.actorId()))
            .andEnum("action", "action", query.action())
            .andEq("resource_type", "resourceType", blankToNull(query.resourceType()))
            .andEq("resource_id", "resourceId", blankToNull(query.resourceId()))
            .andAtLeast("created_at", "fromTime", UtcTimes.toDb(query.from()))
            .andBefore("created_at", "toTime", UtcTimes.toDb(query.to()))
            .andBefore("id", "cursorId", CursorCodec.decode(query.cursor()));
        where.params().addValue("limit", limit + 1);
        List<AuditRecord> rows = namedJdbc.query(
            "SELECT " + COLUMNS + " FROM audit_log" + where.sql() + " ORDER BY id DESC LIMIT :limit",
            where.params(), this::mapRow);
        return CursorCodec.page(rows, limit, AuditRecord::id);
    }

    @Override
    public AuditHasher.ChainVerification verifyChain(Instant fromInclusive, Instant toExclusive) {
        List<AuditRecord> window = jdbc.query("SELECT " + COLUMNS + " FROM audit_log "
                + "WHERE created_at >= ? AND created_at < ? ORDER BY id ASC LIMIT ?",
            this::mapRow, UtcTimes.toDb(fromInclusive), UtcTimes.toDb(toExclusive), MAX_VERIFY_ROWS + 1);
        if (window.size() > MAX_VERIFY_ROWS) {
            throw new DomainException(ErrorCodes.PARAM_INVALID,
                "审计链校验窗口超过 " + MAX_VERIFY_ROWS + " 条，请按天（或更小窗口）分批校验");
        }
        if (window.isEmpty()) {
            return AuditHasher.verify(List.of());
        }
        Optional<String> previousHash = hashOfRecordBefore(window.get(0).id());
        String expectedPrev = previousHash.orElse(AuditHasher.GENESIS_HASH);
        if (!expectedPrev.equals(genesisIfNull(window.get(0).prevHash()))) {
            return new AuditHasher.ChainVerification(false, 0,
                "窗口首条的 prev_hash 与链上前一条不衔接，可能中间记录被删除", 0);
        }
        if (previousHash.isEmpty()) {
            // 从链首开始的窗口：直接交给领域层唯一实现，避免"两套校验规则"互相漂移
            return AuditHasher.verify(window);
        }
        return verifyWindow(window, expectedPrev);
    }

    // ------------------------------------------------------------------
    // 哈希链辅助
    // ------------------------------------------------------------------

    /**
     * 锁住链尾并读出当前链尾哈希。
     *
     * <p>链尾行缺失时自愈重建：审计写入不能因为一行管理数据被误删就永久失败，
     * 但重建只在"确实查不到"时发生，且用链首常量，不会伪造出一条合法链。</p>
     */
    private String lockHeadAndReadChainTail() {
        List<String> rows = jdbc.queryForList(LOCK_HEAD_SQL, String.class);
        if (!rows.isEmpty() && rows.get(0) != null) {
            return rows.get(0);
        }
        jdbc.update("INSERT INTO audit_chain_head (id, last_hash, updated_at) VALUES (1, ?, ?)",
            AuditHasher.GENESIS_HASH, UtcTimes.toDb(now()));
        return AuditHasher.GENESIS_HASH;
    }

    private Optional<String> hashOfRecordBefore(long id) {
        List<String> rows = jdbc.queryForList("SELECT hash FROM audit_log WHERE id < ? ORDER BY id DESC LIMIT 1",
            String.class, id);
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
    }

    /**
     * 窗口不从链首开始时逐条复算。
     *
     * <p>复算规则与 {@link AuditHasher#verify} 完全一致（用同一个
     * {@link AuditHasher#computeHash}），区别只在于"期望的前一条哈希"来自窗口外的锚点，
     * 而不是链首常量。</p>
     */
    private static AuditHasher.ChainVerification verifyWindow(List<AuditRecord> window, String anchorHash) {
        String expectedPrev = anchorHash;
        for (int i = 0; i < window.size(); i++) {
            AuditRecord record = window.get(i);
            String actualPrev = genesisIfNull(record.prevHash());
            if (!expectedPrev.equals(actualPrev)) {
                return new AuditHasher.ChainVerification(false, i, "prev_hash 不连续，可能被删除或篡改", i);
            }
            if (!AuditHasher.computeHash(actualPrev, record).equals(record.hash())) {
                return new AuditHasher.ChainVerification(false, i, "哈希不可复算，记录内容被修改", i);
            }
            expectedPrev = record.hash();
        }
        return new AuditHasher.ChainVerification(true, -1, "", window.size());
    }

    private static String genesisIfNull(String hash) {
        return hash == null || hash.isBlank() ? AuditHasher.GENESIS_HASH : hash;
    }

    private static AuditRecord toRecord(long id, AuditAppendix appendix, String prevHash, String hash) {
        return new AuditRecord(id, appendix.traceId(), appendix.actorType(), appendix.actorId(), appendix.action(),
            appendix.resourceType(), appendix.resourceId(), appendix.beforeJson(), appendix.afterJson(),
            appendix.ip(), appendix.userAgent(), appendix.result(), appendix.createdAt(), prevHash, hash);
    }

    private AuditRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new AuditRecord(
            rs.getLong("id"),
            rs.getString("trace_id"),
            AuditRecord.ActorType.valueOf(rs.getString("actor_type")),
            rs.getString("actor_id"),
            AuditAction.valueOf(rs.getString("action")),
            rs.getString("resource_type"),
            rs.getString("resource_id"),
            rs.getString("before_json"),
            rs.getString("after_json"),
            rs.getString("ip"),
            rs.getString("user_agent"),
            AuditResult.valueOf(rs.getString("result")),
            UtcTimes.readInstant(rs, "created_at"),
            rs.getString("prev_hash"),
            rs.getString("hash"));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
