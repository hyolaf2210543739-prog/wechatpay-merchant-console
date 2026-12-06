package io.github.wxmc.adapter.persistence.repository;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.KeyHolder;

/**
 * 仓储公共基类：连接模板、时钟、自增主键回传与版本号语义。
 *
 * <p><b>为什么自己 new 模板而不注入 {@code JdbcTemplate} Bean</b>：
 * 仓储只需要一个 {@link DataSource}，多一个必须存在的 Bean 就多一个
 * "bootstrap 忘了配就整个应用起不来"的失败点。模板本身是无状态薄封装，
 * 每个仓储各持一份没有额外代价，却让装配依赖收敛成"给我 DataSource + Clock"。</p>
 *
 * <p><b>版本号语义（贯穿全部聚合的乐观锁）</b>：领域对象的 {@code version} 表示
 * "已经发生过多少次变更"，每次状态迁移自增 1；而库里的 {@code version} 是"已落库的变更次数"。
 * 因此落库时用 {@code WHERE version = 领域version - 1} 作为期望值，成功后 {@code version = version + 1}。
 * 这样两个并发事务读同一行（库内 version=0）各自迁移一次（内存 version 都变成 1）时，
 * 第二个事务的 {@code WHERE version = 0} 必然落空并返回 false——由上层重试，
 * 而不是后写者静默覆盖先写者。</p>
 */
abstract class AbstractJdbcRepository {

    /** 单页上限之外的兜底值：某些端口只给 limit 不给 cursor。 */
    protected static final int DEFAULT_LIMIT = 100;

    protected final JdbcTemplate jdbc;
    protected final NamedParameterJdbcTemplate namedJdbc;
    private final Clock clock;

    protected AbstractJdbcRepository(DataSource dataSource, Clock clock) {
        Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = new JdbcTemplate(dataSource);
        this.namedJdbc = new NamedParameterJdbcTemplate(dataSource);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** 统一时间源：所有 {@code updated_at}/{@code created_at} 都取自这里，测试可注入固定时钟。 */
    protected Instant now() {
        return clock.instant();
    }

    protected Clock clock() {
        return clock;
    }

    /**
     * 取自增主键。
     *
     * <p>取不到就抛错而不是返回 0：主键为 0 会让状态流水、退款单关联到"不存在的订单"，
     * 那种脏数据只能靠人工修库收拾。</p>
     */
    protected static long requireGeneratedId(KeyHolder keyHolder) {
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "插入成功但未能取得自增主键");
        }
        return key.longValue();
    }

    /** 由内存中的领域版本推出"库里应当是多少"。 */
    protected static int storedVersionFor(int domainVersion) {
        return domainVersion - 1;
    }

    /** 规整 limit，避免调用方传 0 或天文数字。 */
    protected static int normalizeLimit(int limit, int max) {
        if (limit <= 0) {
            return Math.min(DEFAULT_LIMIT, max);
        }
        return Math.min(limit, max);
    }

    /** 空串归一为 {@code null}：库里"没填"与"填了空串"必须只有一种表示，否则索引与查询会分叉。 */
    protected static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
