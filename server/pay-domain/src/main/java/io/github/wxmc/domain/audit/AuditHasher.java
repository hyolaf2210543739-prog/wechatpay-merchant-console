package io.github.wxmc.domain.audit;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.List;

/**
 * 审计哈希链（企划书 13.5）。
 *
 * <pre>
 *   hash_n = SHA256( prev_hash_{n-1} + canonical_json(第 n 条除 hash 外的全部字段) )
 * </pre>
 *
 * <p><b>为什么要自实现 canonical JSON</b>：链的可用性取决于"同样的数据永远序列化成同样的字节"。
 * 用 Jackson 的默认序列化，字段顺序、空值处理、日期格式可能随版本变化，
 * 一次依赖升级就会让历史链全部校验失败——那等于把审计表废掉。</p>
 *
 * <p>本实现的规范化规则（跟随 RFC 8785 的思路，但只保留必要部分）：</p>
 * <ul>
 *   <li>字段顺序固定（按表结构顺序，不按字典序），不使用 map 序列化；</li>
 *   <li>字符串按 RFC 8259 转义，控制字符一律 {@code \\u00XX}；</li>
 *   <li>{@code null} 序列化为字面量 {@code null}；</li>
 *   <li>时间统一 {@link Instant#toString()}（UTC、毫秒精度可选）；</li>
 *   <li>{@code before_json} / {@code after_json} 作为<b>字符串</b>嵌入，避免其内部格式影响链。</li>
 * </ul>
 */
public final class AuditHasher {

    /** 链首的 prev_hash：全 0，长度与 SHA-256 十六进制一致。 */
    public static final String GENESIS_HASH = "0".repeat(64);

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private AuditHasher() {
    }

    /**
     * 生成规范化 JSON（不含 id / prev_hash / hash）。
     */
    public static String canonicalJson(AuditRecord record) {
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        appendField(sb, "trace_id", record.traceId(), true);
        appendField(sb, "actor_type", record.actorType().name(), false);
        appendField(sb, "actor_id", record.actorId(), false);
        appendField(sb, "action", record.action().name(), false);
        appendField(sb, "resource_type", record.resourceType(), false);
        appendField(sb, "resource_id", record.resourceId(), false);
        appendField(sb, "before_json", record.beforeJson(), false);
        appendField(sb, "after_json", record.afterJson(), false);
        appendField(sb, "ip", record.ip(), false);
        appendField(sb, "user_agent", record.userAgent(), false);
        appendField(sb, "result", record.result().name(), false);
        appendField(sb, "created_at", formatInstant(record.createdAt()), false);
        sb.append('}');
        return sb.toString();
    }

    /**
     * 计算本条哈希。{@code prevHash} 传链首时使用 {@link #GENESIS_HASH}。
     */
    public static String computeHash(String prevHash, AuditRecord record) {
        String effectivePrev = prevHash == null || prevHash.isBlank() ? GENESIS_HASH : prevHash;
        return sha256Hex(effectivePrev + canonicalJson(record));
    }

    /**
     * 校验整条链：prev_hash 连续性 + 每条自身哈希可复算。
     */
    public static ChainVerification verify(List<AuditRecord> records) {
        if (records == null || records.isEmpty()) {
            return new ChainVerification(true, -1, "", 0);
        }
        String expectedPrev = GENESIS_HASH;
        for (int i = 0; i < records.size(); i++) {
            AuditRecord record = records.get(i);
            String actualPrev = record.prevHash() == null ? GENESIS_HASH : record.prevHash();
            if (!expectedPrev.equals(actualPrev)) {
                return new ChainVerification(false, i, "prev_hash 不连续，可能被删除或篡改", i);
            }
            String recomputed = computeHash(actualPrev, record);
            if (!recomputed.equals(record.hash())) {
                return new ChainVerification(false, i, "哈希不可复算，记录内容被修改", i);
            }
            expectedPrev = record.hash();
        }
        return new ChainVerification(true, -1, "", records.size());
    }

    private static void appendField(StringBuilder sb, String name, String value, boolean first) {
        if (!first) {
            sb.append(',');
        }
        sb.append('"').append(name).append("\":");
        if (value == null) {
            sb.append("null");
        } else {
            appendEscaped(sb, value);
        }
    }

    private static void appendEscaped(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    /**
     * 时间统一截断到毫秒再参与哈希。
     *
     * <p>审计表的时间列是 {@code DATETIME(3)/TIMESTAMP(3)}，只能存到毫秒；
     * 若用 {@code Instant.now()} 的纳秒值参与哈希，写入时和回读时必然不同，
     * 于是"链校验永远失败"——这正是本项目上线前被冒烟测试抓到的真实缺陷。</p>
     */
    private static String formatInstant(Instant instant) {
        return instant.truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString();
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return toHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "当前 JRE 不支持 SHA-256");
        }
    }

    private static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xFF;
            out[i * 2] = HEX[b >>> 4];
            out[i * 2 + 1] = HEX[b & 0x0F];
        }
        return new String(out);
    }

    /**
     * 链校验结果。
     *
     * @param valid        整链是否完整
     * @param brokenIndex  首个异常记录下标（-1 表示无）
     * @param reason       异常原因
     * @param checkedCount 已校验条数
     */
    public record ChainVerification(boolean valid, int brokenIndex, String reason, int checkedCount) {
        public void requireValid() {
            if (!valid) {
                throw new DomainException(ErrorCodes.AUDIT_CHAIN_BROKEN,
                    "审计哈希链断裂（第 " + brokenIndex + " 条）：" + reason);
            }
        }
    }
}
