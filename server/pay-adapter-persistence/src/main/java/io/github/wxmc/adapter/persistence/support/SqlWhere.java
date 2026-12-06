package io.github.wxmc.adapter.persistence.support;

import java.util.Collection;
import java.util.List;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/**
 * 动态查询条件的拼装器：只拼"列名 + 占位符"，值永远走命名参数。
 *
 * <p><b>为什么值得单独做一个类</b>：订单/退款/审计三个检索接口的过滤条件有 6~8 个，
 * 手写 {@code if (x != null) sql.append(" AND ...")} 极易漏掉某个条件与参数的对应关系
 * （多一个 {@code ?} 或少一个参数就是运行期异常，而且往往只在某个特定筛选组合下才触发）。
 * 把"条件"和"参数"放在同一次调用里登记，两者的数量与顺序就不可能对不上。</p>
 *
 * <p>安全约束（企划书 11.6 A03）：本类只接受**调用方传入的常量列名**，
 * 绝不接受来自请求的字符串——排序/筛选字段必须走白名单枚举，不做字符串拼接。</p>
 *
 */
public final class SqlWhere {

    private final StringBuilder clause = new StringBuilder();
    private final MapSqlParameterSource params = new MapSqlParameterSource();
    private boolean empty = true;

    private SqlWhere() {
    }

    public static SqlWhere create() {
        return new SqlWhere();
    }

    /** 无条件片段（片段里引用已登记的参数名）。 */
    public SqlWhere and(String rawCondition) {
        appendCondition(rawCondition);
        return this;
    }

    /** 等值条件；{@code value} 为空时条件整体忽略。 */
    public SqlWhere andEq(String column, String paramName, Object value) {
        if (value == null) {
            return this;
        }
        params.addValue(paramName, value);
        appendCondition(column + " = :" + paramName);
        return this;
    }

    /** 枚举名条件（{@code Enum#name()} 落库，避免枚举顺序耦合）。 */
    public SqlWhere andEnum(String column, String paramName, Enum<?> value) {
        return value == null ? this : andEq(column, paramName, value.name());
    }

    /** {@code >=} 条件（含边界）。 */
    public SqlWhere andAtLeast(String column, String paramName, Object value) {
        if (value == null) {
            return this;
        }
        params.addValue(paramName, value);
        appendCondition(column + " >= :" + paramName);
        return this;
    }

    /** {@code <} 条件（不含边界），时间窗口统一用"左闭右开"。 */
    public SqlWhere andBefore(String column, String paramName, Object value) {
        if (value == null) {
            return this;
        }
        params.addValue(paramName, value);
        appendCondition(column + " < :" + paramName);
        return this;
    }

    /** {@code <=} 条件（含边界）。 */
    public SqlWhere andAtMost(String column, String paramName, Object value) {
        if (value == null) {
            return this;
        }
        params.addValue(paramName, value);
        appendCondition(column + " <= :" + paramName);
        return this;
    }

    /**
     * {@code IN} 条件；集合为空时追加恒假条件（{@code 1 = 0}）。
     *
     * <p>这里"空集合 ⇒ 查不到任何数据"是刻意的：数据权限的空集合语义是
     * "一个商户都不可见"，绝不能退化成"不过滤 = 全部可见"（企划书 11.6 A01）。</p>
     */
    public SqlWhere andIn(String column, String paramName, Collection<?> values) {
        if (values == null || values.isEmpty()) {
            appendCondition("1 = 0");
            return this;
        }
        params.addValue(paramName, List.copyOf(values));
        appendCondition(column + " IN (:" + paramName + ")");
        return this;
    }

    /** 枚举名 {@code IN} 条件（落库存枚举名，避免枚举序号耦合）；空集合忽略。 */
    public SqlWhere andEnumIn(String column, String paramName, Collection<? extends Enum<?>> values) {
        if (values == null || values.isEmpty()) {
            return this;
        }
        List<String> names = values.stream().map(Enum::name).toList();
        return andInOptional(column, paramName, names);
    }

    /** {@code IN} 条件；集合为空时**忽略**该条件（用于可选筛选而非权限过滤）。 */
    public SqlWhere andInOptional(String column, String paramName, Collection<?> values) {
        if (values == null || values.isEmpty()) {
            return this;
        }
        params.addValue(paramName, List.copyOf(values));
        appendCondition(column + " IN (:" + paramName + ")");
        return this;
    }

    public boolean isEmpty() {
        return empty;
    }

    /** 返回可直接拼到 SQL 后面的片段，形如 {@code " WHERE a = :a AND b < :b"}。 */
    public String sql() {
        return empty ? "" : " WHERE " + clause;
    }

    public MapSqlParameterSource params() {
        return params;
    }

    private void appendCondition(String condition) {
        if (!empty) {
            clause.append(" AND ");
        }
        clause.append(condition);
        empty = false;
    }
}
