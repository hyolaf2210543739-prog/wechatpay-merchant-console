package io.github.wxmc.adapter.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Schema 一致性守护：MySQL 迁移脚本与 H2 测试 schema 的表名、列名必须完全一致。
 *
 * <p><b>为什么这条测试比"注意保持同步"的代码评审更可靠</b>：仓储层的集成测试跑在 H2 上，
 * 一旦两边结构分叉，测试会继续全绿而生产环境在第一次访问新列时就炸
 * （典型现象是"测试通过、上线后 500"）。让测试直接比对两份 DDL 的骨架，
 * 分叉会在提交时立刻变成红色。</p>
 *
 * <p>只比对表名与列名，不比对类型：H2 的 MySQL 兼容模式在 {@code DATETIME(3)}、
 * {@code JSON}、{@code MEDIUMTEXT} 这些类型上只能用等价物（{@code TIMESTAMP(3)}/CLOB）。
 * 类型差异由集成测试"真实执行一遍 SQL"来覆盖，这比文本比对更能证明可用性。</p>
 */
class SchemaParityTest {

    private static final List<String> MIGRATIONS = List.of(
        "/db/migration/V1__init_schema.sql",
        "/db/migration/V2__seed_rbac.sql",
        "/db/migration/V3__audit_chain_head.sql",
        "/db/migration/V4__merchant_secrets.sql");

    private static final String H2_SCHEMA = "/db/test/h2-schema.sql";

    /** 约束与索引不是列，解析时必须跳过。 */
    private static final Set<String> NON_COLUMN_KEYWORDS = Set.of(
        "primary", "unique", "key", "index", "constraint", "foreign", "check", "fulltext", "spatial");

    @Test
    @DisplayName("H2 测试 schema 与 MySQL 迁移 DDL 的表集合、列集合一致")
    void h2SchemaMirrorsMysqlDdl() throws IOException {
        Map<String, Set<String>> mysql = parseMigrations();
        Map<String, Set<String>> h2 = parseSql(read(H2_SCHEMA));

        assertThat(h2.keySet())
            .as("表名集合必须一致（H2 缺失会导致集成测试覆盖不到该表；H2 多出则是孤儿表）")
            .containsExactlyInAnyOrderElementsOf(mysql.keySet());

        for (Map.Entry<String, Set<String>> entry : mysql.entrySet()) {
            assertThat(h2.get(entry.getKey()))
                .as("表 %s 的列名集合必须一致", entry.getKey())
                .containsExactlyInAnyOrderElementsOf(entry.getValue());
        }
    }

    @Test
    @DisplayName("迁移脚本包含 V1/V2/V3，且链尾锁表只在 V3 中创建")
    void migrationSetIsComplete() throws IOException {
        for (String migration : MIGRATIONS) {
            assertThat(read(migration)).as("迁移文件必须存在: %s", migration).isNotBlank();
        }
        assertThat(parseMigrations()).containsKey("audit_chain_head");
        // V1 一旦被改动，历史环境的 checksum 校验会失败，因此这里顺便守住"V1 不含链尾表"
        assertThat(parseSql(read(MIGRATIONS.get(0)))).doesNotContainKey("audit_chain_head");
    }

    // ------------------------------------------------------------------
    // 解析（不引第三方库：只需要处理 CREATE TABLE 的骨架）
    // ------------------------------------------------------------------

    /**
     * 把全部迁移按版本顺序拼成一份 DDL 再解析。
     *
     * <p>必须拼接后再解析：后续版本用 {@code ALTER TABLE} 加列，单独解析 V4 是解析不出
     * 任何列的（它不建表）；只有放在 V1 之后，加列才会落到已有的表上。</p>
     */
    private static Map<String, Set<String>> parseMigrations() throws IOException {
        StringBuilder merged = new StringBuilder();
        for (String migration : MIGRATIONS) {
            merged.append(read(migration)).append('\n');
        }
        return parseSql(merged.toString());
    }

    private static String read(String resource) throws IOException {
        InputStream stream = SchemaParityTest.class.getResourceAsStream(resource);
        if (stream == null) {
            throw new IllegalStateException("测试资源不存在: " + resource);
        }
        try (stream) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 解析一段 SQL 文本里的 {@code CREATE TABLE} 与 {@code ALTER TABLE ... ADD COLUMN}。 */
    static Map<String, Set<String>> parseSql(String sql) {
        String stripped = stripComments(sql);
        Map<String, Set<String>> tables = new LinkedHashMap<>();
        parseCreateTables(stripped, tables);
        applyAlterTables(stripped, tables);
        return tables;
    }

    /**
     * 处理后续版本用 {@code ALTER TABLE ... ADD COLUMN} 加列的情况。
     *
     * <p>为什么要支持它：迁移文件是可追加的（V4 起就是加列），如果一致性测试只认
     * {@code CREATE TABLE}，加列后 H2 测试库会"意外地"与生产库分叉而测试依然为绿——
     * 那正是这条测试要防的事。</p>
     */
    private static void applyAlterTables(String stripped, Map<String, Set<String>> tables) {
        var alterMatcher = Pattern.compile("(?is)alter\\s+table\\s+([`\"\\w.]+)([^;]*)").matcher(stripped);
        var addMatcher = Pattern.compile("(?is)\\badd\\s+(?:column\\s+)?([a-z_][a-z0-9_]*)");
        while (alterMatcher.find()) {
            String table = alterMatcher.group(1).replace("`", "").replace("\"", "").toLowerCase(Locale.ROOT);
            Set<String> columns = tables.get(table);
            if (columns == null) {
                continue;
            }
            var additions = addMatcher.matcher(alterMatcher.group(2));
            while (additions.find()) {
                columns.add(additions.group(1).toLowerCase(Locale.ROOT));
            }
        }
    }

    private static void parseCreateTables(String stripped, Map<String, Set<String>> tables) {
        String lower = stripped.toLowerCase(Locale.ROOT);
        int index = 0;
        while (true) {
            int createAt = lower.indexOf("create table", index);
            if (createAt < 0) {
                return;
            }
            int cursor = createAt + "create table".length();
            while (cursor < stripped.length() && stripped.charAt(cursor) == ' ') {
                cursor++;
            }
            int openParen = stripped.indexOf('(', cursor);
            if (openParen < 0) {
                return;
            }
            String tableName = stripped.substring(cursor, openParen).trim()
                .replace("`", "")
                .replace("\"", "")
                .toLowerCase(Locale.ROOT)
                .split("\\s")[0];
            int closeParen = matchingParen(stripped, openParen);
            if (closeParen < 0) {
                return;
            }
            tables.put(tableName, parseColumns(stripped.substring(openParen + 1, closeParen)));
            index = closeParen + 1;
        }
    }

    private static Set<String> parseColumns(String body) {
        Set<String> columns = new LinkedHashSet<>();
        for (String fragment : splitTopLevel(body)) {
            String trimmed = fragment.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String firstWord = trimmed.split("[\\s(]+", 2)[0].toLowerCase(Locale.ROOT)
                .replace("`", "")
                .replace("\"", "");
            if (NON_COLUMN_KEYWORDS.contains(firstWord)) {
                continue;
            }
            columns.add(firstWord);
        }
        return columns;
    }

    private static int matchingParen(String text, int openIndex) {
        int depth = 0;
        boolean inSingleQuote = false;
        for (int i = openIndex; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '\'' && (i == 0 || text.charAt(i - 1) != '\\')) {
                inSingleQuote = !inSingleQuote;
                continue;
            }
            if (inSingleQuote) {
                continue;
            }
            if (current == '(') {
                depth++;
            } else if (current == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 按顶层逗号切分（忽略括号与单引号内的逗号，例如 {@code COMMENT 'A, B'}）。 */
    private static List<String> splitTopLevel(String body) {
        List<String> fragments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        boolean inSingleQuote = false;
        for (int i = 0; i < body.length(); i++) {
            char character = body.charAt(i);
            if (character == '\'' && (i == 0 || body.charAt(i - 1) != '\\')) {
                inSingleQuote = !inSingleQuote;
            }
            if (!inSingleQuote) {
                if (character == '(') {
                    depth++;
                } else if (character == ')') {
                    depth--;
                } else if (character == ',' && depth == 0) {
                    fragments.add(current.toString());
                    current.setLength(0);
                    continue;
                }
            }
            current.append(character);
        }
        fragments.add(current.toString());
        return fragments;
    }

    private static String stripComments(String sql) {
        StringBuilder withoutBlockComments = new StringBuilder();
        int cursor = 0;
        while (cursor < sql.length()) {
            int start = sql.indexOf("/*", cursor);
            if (start < 0) {
                withoutBlockComments.append(sql, cursor, sql.length());
                break;
            }
            withoutBlockComments.append(sql, cursor, start);
            int end = sql.indexOf("*/", start + 2);
            if (end < 0) {
                break;
            }
            cursor = end + 2;
        }
        StringBuilder result = new StringBuilder(withoutBlockComments.length());
        for (String line : withoutBlockComments.toString().split("\n", -1)) {
            int commentAt = line.indexOf("--");
            result.append(commentAt >= 0 ? line.substring(0, commentAt) : line).append('\n');
        }
        return result.toString();
    }
}
