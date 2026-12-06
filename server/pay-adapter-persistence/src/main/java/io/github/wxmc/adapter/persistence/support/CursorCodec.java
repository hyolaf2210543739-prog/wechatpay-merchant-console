package io.github.wxmc.adapter.persistence.support;

import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.function.ToLongFunction;

/**
 * 游标编解码：把"上一页最后一条的主键"变成对前端不透明的字符串。
 *
 * <p><b>为什么用 base64url 包一层而不是直接吐数字</b>：
 * 明文数字会让前端（和压测脚本）有"我可以自己拼 cursor"的错觉，
 * 于是出现 {@code cursor=99999999} 这类越界调用；一旦将来改成
 * {@code (created_at,id)} 复合游标，明文格式就会变成破坏性变更。
 * 加一层不透明编码后，游标的内部结构可以随时演进，前端只当它是令牌。</p>
 *
 * <p>同时解码端刻意保留"明文数字也能接受"的兼容分支：老版本的链接、
 * 手工排查时贴进来的 {@code cursor=123} 依然可用，不会因为格式识别失败就 500。</p>
 *
 * <p>分页约定（企划书 8：禁止大偏移 {@code offset}）：一律 {@code ORDER BY id DESC}
 * 加 {@code id < cursor} 的 keyset 条件，翻到第 100 页和第 1 页的代价一样。</p>
 */
public final class CursorCodec {

    /** 未传 limit 时的默认页大小。 */
    public static final int DEFAULT_PAGE_SIZE = 20;
    /** 单页上限：避免一次拉 1 万行把结果集塞进内存（企划书 8 / 12.5）。 */
    public static final int MAX_PAGE_SIZE = 200;

    private static final String PREFIX = "i:";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private CursorCodec() {
    }

    /**
     * 编码主键为游标。
     *
     * @return {@code null} 表示没有下一页
     */
    public static String encode(Long id) {
        if (id == null) {
            return null;
        }
        return ENCODER.encodeToString((PREFIX + id).getBytes(StandardCharsets.UTF_8));
    }

    /** 规整页大小：越界即夹紧到 [1, {@link #MAX_PAGE_SIZE}]，负值/零按默认值处理。 */
    public static int normalizeLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_PAGE_SIZE;
        }
        return Math.min(limit, MAX_PAGE_SIZE);
    }

    /**
     * 把"多取一条"的结果集裁成 {@link CursorPage}。
     *
     * <p>调用方按 {@code limit + 1} 查询：多出来的那一条只用于判断"还有没有下一页"，
     * 不必再发一次 {@code COUNT(*)}（大表上 count 比翻页本身还贵）。</p>
     */
    public static <T> CursorPage<T> page(List<T> rows, int limit, ToLongFunction<T> idExtractor) {
        if (rows.size() <= limit) {
            return new CursorPage<>(List.copyOf(rows), null);
        }
        List<T> items = List.copyOf(rows.subList(0, limit));
        return new CursorPage<>(items, encode(idExtractor.applyAsLong(items.get(items.size() - 1))));
    }

    /**
     * 解码游标为主键。
     *
     * @param cursor 空串 / {@code null} 视为"从头开始"，返回 {@code null}
     * @throws DomainException 游标被篡改或格式非法（{@code PARAM_INVALID}），
     *                         而不是静默忽略——静默忽略会让"翻页跳数据"变成隐性 bug
     */
    public static Long decode(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        String trimmed = cursor.trim();
        if (isDigits(trimmed)) {
            return parseId(trimmed);
        }
        String decoded;
        try {
            decoded = new String(DECODER.decode(trimmed), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "游标格式不合法");
        }
        if (!decoded.startsWith(PREFIX)) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "游标格式不合法");
        }
        return parseId(decoded.substring(PREFIX.length()));
    }

    private static boolean isDigits(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) < '0' || value.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    private static Long parseId(String raw) {
        try {
            long id = Long.parseLong(raw);
            if (id < 0) {
                throw new DomainException(ErrorCodes.PARAM_INVALID, "游标格式不合法");
            }
            return id;
        } catch (NumberFormatException ex) {
            throw new DomainException(ErrorCodes.PARAM_INVALID, "游标格式不合法");
        }
    }
}
