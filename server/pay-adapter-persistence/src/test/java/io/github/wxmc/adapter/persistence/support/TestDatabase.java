package io.github.wxmc.adapter.persistence.support;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.h2.tools.RunScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 测试用 H2 数据库（每个测试类一个库，每个用例前清空业务表）。
 *
 * <p>每个用例一个全新库（建库 + 执行约 30 条 DDL 只需几十毫秒）：比"清表"更难写出
 * 互相污染的用例，尤其是审计哈希链这种"链尾状态会跨用例残留"的场景。</p>
 *
 * <p>URL 参数与生产口径对齐：{@code MODE=MySQL} 让 {@code ON DUPLICATE KEY}、
 * {@code DATETIME} 语义贴近 MySQL；{@code DATABASE_TO_LOWER=TRUE} 让标识符大小写
 * 与 MySQL 的 lower_case_table_names=1 一致，避免"本地通过、线上找不到表"。</p>
 */
public final class TestDatabase {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final TransactionTemplate transactionTemplate;

    private TestDatabase(DataSource dataSource) {
        this.dataSource = dataSource;
        this.jdbc = new JdbcTemplate(dataSource);
        this.namedJdbc = new NamedParameterJdbcTemplate(dataSource);
        this.transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /** 建一个独立的 H2 库并加载 schema（每次调用都是全新库，用例之间零共享状态）。 */
    public static TestDatabase create(String name) {
        String dbName = "wxmc_" + name.toLowerCase() + "_" + SEQUENCE.incrementAndGet();
        String url = "jdbc:h2:mem:" + dbName
            + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE";
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "sa", "");
        TestDatabase database = new TestDatabase(dataSource);
        database.runSchema();
        return database;
    }

    private void runSchema() {
        try (Connection connection = dataSource.getConnection()) {
            var stream = TestDatabase.class.getResourceAsStream("/db/test/h2-schema.sql");
            if (stream == null) {
                throw new IllegalStateException("找不到测试 schema: /db/test/h2-schema.sql");
            }
            RunScript.execute(connection, new InputStreamReader(stream, StandardCharsets.UTF_8));
        } catch (SQLException ex) {
            throw new IllegalStateException("初始化 H2 测试 schema 失败", ex);
        }
    }

    public DataSource dataSource() {
        return dataSource;
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    public NamedParameterJdbcTemplate namedJdbc() {
        return namedJdbc;
    }

    /** 需要显式事务的用例（审计链 append、行锁）用它包一层，等价于生产里的 {@code @Transactional}。 */
    public TransactionTemplate tx() {
        return transactionTemplate;
    }
}
