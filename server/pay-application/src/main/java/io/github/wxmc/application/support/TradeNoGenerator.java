package io.github.wxmc.application.support;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * 商户单号生成器。
 *
 * <p>格式：{@code WXMC + yyyyMMddHHmmss + 8 位 base36 随机}（共 26 位，≤32 位限制）。
 * 时间前缀让单号在人工排查时可读，随机后缀避免同秒碰撞；真正的兜底是
 * {@code out_trade_no} 唯一索引——生成器只是把冲突概率降到可忽略。</p>
 */
public class TradeNoGenerator {

    private static final DateTimeFormatter FORMATTER =
        DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);
    private static final char[] BASE36 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".toCharArray();
    private static final int RANDOM_LENGTH = 8;

    private final SecureRandom random;

    public TradeNoGenerator() {
        this(new SecureRandom());
    }

    public TradeNoGenerator(SecureRandom random) {
        this.random = random;
    }

    /** 支付单号。 */
    public String nextOrderNo(Instant now) {
        return "WXMC" + FORMATTER.format(now) + randomSuffix();
    }

    /** 退款单号：前缀 RF 便于与支付单区分。 */
    public String nextRefundNo(Instant now) {
        return "WXRF" + FORMATTER.format(now) + randomSuffix();
    }

    private String randomSuffix() {
        StringBuilder sb = new StringBuilder(RANDOM_LENGTH);
        for (int i = 0; i < RANDOM_LENGTH; i++) {
            sb.append(BASE36[random.nextInt(BASE36.length)]);
        }
        return sb.toString();
    }
}
