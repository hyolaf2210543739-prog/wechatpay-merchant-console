package io.github.wxmc.application.support;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.domain.order.TradeNoRules;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 商户单号生成器。
 *
 * <p>单号是四道闸第一道（唯一索引）的载体：格式必须被渠道接受（≤32 位、字符集受限），
 * 前缀让排查时可读，随机后缀把碰撞概率压到可忽略。</p>
 */
class TradeNoGeneratorTest {

    private static final Instant NOW = Instant.parse("2026-12-06T03:00:00Z");

    private final TradeNoGenerator generator = new TradeNoGenerator();

    @Test
    @DisplayName("支付单号：WXMC 前缀 + 可读时间前缀 + 8 位随机，长度 ≤ 32 且符合渠道字符集")
    void orderNoFormat() {
        String orderNo = generator.nextOrderNo(NOW);

        assertThat(orderNo).startsWith("WXMC20261206030000");
        assertThat(orderNo).hasSize(26);
        assertThat(orderNo).matches("^[0-9A-Za-z]{6,32}$");
        assertThat(TradeNoRules.requireValid(orderNo, "out_trade_no")).isEqualTo(orderNo);
    }

    @Test
    @DisplayName("退款单号：WXRF 前缀可与支付单区分，同样 ≤ 32 位")
    void refundNoFormat() {
        String refundNo = generator.nextRefundNo(NOW);

        assertThat(refundNo).startsWith("WXRF20261206030000");
        assertThat(refundNo).hasSize(26);
        assertThat(TradeNoRules.requireValid(refundNo, "out_refund_no")).isEqualTo(refundNo);
        assertThat(refundNo.charAt(2)).isNotEqualTo(generator.nextOrderNo(NOW).charAt(2));
    }

    @Test
    @DisplayName("批量生成不重复（1 万个单号无碰撞；真兜底仍是唯一索引）")
    void bulkGenerationHasNoCollision() {
        Set<String> orderNos = new HashSet<>();
        Set<String> refundNos = new HashSet<>();

        for (int i = 0; i < 10_000; i++) {
            orderNos.add(generator.nextOrderNo(NOW));
            refundNos.add(generator.nextRefundNo(NOW));
        }

        assertThat(orderNos).hasSize(10_000);
        assertThat(refundNos).hasSize(10_000);
        orderNos.retainAll(refundNos);
        assertThat(orderNos).as("支付单号与退款单号不会互相碰撞").isEmpty();
    }

    @Test
    @DisplayName("时间前缀随时钟变化：不同秒的单号前缀不同（人工排查时能看出下单时刻）")
    void timePrefixFollowsClock() {
        String first = generator.nextOrderNo(NOW);
        String later = generator.nextOrderNo(NOW.plusSeconds(90));

        assertThat(first.substring(4, 18)).isEqualTo("20261206030000");
        assertThat(later.substring(4, 18)).isEqualTo("20261206030130");
    }

    @Test
    @DisplayName("注入 SecureRandom 后可复现：同样的随机源产生同样的后缀")
    void seededRandomIsReproducible() {
        TradeNoGenerator left = new TradeNoGenerator(new java.security.SecureRandom() {
            private static final long serialVersionUID = 1L;

            @Override
            public int nextInt(int bound) {
                return 1;
            }
        });
        TradeNoGenerator right = new TradeNoGenerator(new java.security.SecureRandom() {
            private static final long serialVersionUID = 1L;

            @Override
            public int nextInt(int bound) {
                return 1;
            }
        });

        assertThat(left.nextOrderNo(NOW)).isEqualTo(right.nextOrderNo(NOW));
        assertThat(left.nextOrderNo(NOW)).endsWith("11111111");
    }
}
