package io.github.wxmc.adapter.persistence.support;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * {@code Instant} 与数据库 {@code DATETIME(3)} 的双向转换。
 *
 * <p><b>为什么必须集中在这一处</b>：全库时间都以 UTC 存储（企划书 8 / 附录 B），
 * 而 JDBC 的 {@code DATETIME} 是无时区字面量。一旦有人在某个仓储里顺手用了
 * {@code Timestamp.from(instant)}（它按 JVM 默认时区展开）或
 * {@code rs.getTimestamp(...).toInstant()}，同一份数据在两个时区的机器上就会
 * 读写不一致：白天是对的，部署到 Asia/Shanghai 的机器上就整体偏移 8 小时。
 * 所以这里显式固定 {@link ZoneOffset#UTC}，并且全仓只允许通过本类做转换。</p>
 *
 * <p>另外统一截断到毫秒：{@code DATETIME(3)} 只保留毫秒，若不在写入前截断，
 * 读回来的值会与内存中的对象不同（纳秒被静默丢弃），审计哈希链会因此
 * 出现"同一条记录两小时内能校验通过、两天后校验失败"的诡异问题。</p>
 */
public final class UtcTimes {

    private UtcTimes() {
    }

    /** {@code Instant} → UTC {@code LocalDateTime}（毫秒精度），{@code null} 安全。 */
    public static LocalDateTime toDb(Instant instant) {
        if (instant == null) {
            return null;
        }
        return LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    /** UTC {@code LocalDateTime} → {@code Instant}，{@code null} 安全。 */
    public static Instant fromDb(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    /** 读取 {@code DATETIME(3)} 列，{@code null} 安全。 */
    public static Instant readInstant(ResultSet rs, String column) throws SQLException {
        return fromDb(rs.getObject(column, LocalDateTime.class));
    }

    /** 读取 {@code DATE} 列，{@code null} 安全。 */
    public static LocalDate readDate(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDate.class);
    }

    /** 读取可能为空的 {@code BIGINT} 列（用于可空主键/外键）。 */
    public static Long readNullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
