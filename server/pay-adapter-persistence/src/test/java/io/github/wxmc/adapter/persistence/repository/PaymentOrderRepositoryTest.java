package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.application.port.PaymentOrderRepository;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.OrderSource;
import io.github.wxmc.domain.order.OrderStateTransition;
import io.github.wxmc.domain.order.OrderStatus;
import io.github.wxmc.domain.order.PaymentOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcPaymentOrderRepository} 集成测试（真实 H2 + 真实 SQL）。
 *
 * <p>覆盖的四道闸相关语义：{@code out_trade_no} 唯一索引、乐观锁并发冲突、
 * 行锁读取、状态流水落库、游标分页、数据范围过滤。</p>
 */
class PaymentOrderRepositoryTest extends RepositoryTestSupport {

    private JdbcPaymentOrderRepository repository() {
        return new JdbcPaymentOrderRepository(db.dataSource(), TestFixtures.FIXED_CLOCK, cipher);
    }

    @Test
    @DisplayName("插入：金额按分存储、openid 落库为密文、主键回填到聚合")
    void insertPersistsAmountsAndSealedOpenId() {
        JdbcPaymentOrderRepository repository = repository();
        PaymentOrder order = TestFixtures.newOrder("OT20261206000001", 1001L, 12345L);

        long id = repository.insert(order);

        assertThat(id).isPositive();
        assertThat(order.id()).isEqualTo(id);
        byte[] storedCipher = db.jdbc().queryForObject(
            "SELECT payer_open_id_cipher FROM payment_order WHERE id = ?", byte[].class, id);
        assertThat(new String(storedCipher, StandardCharsets.UTF_8))
            .as("payer openid 必须以密文形态落库，库里不能出现明文")
            .doesNotContain("openid-OT20261206000001")
            .startsWith("v1|");

        PaymentOrder loaded = repository.findById(id).orElseThrow();
        assertThat(loaded.payerOpenId()).isEqualTo("openid-OT20261206000001");
        assertThat(loaded.amount().cents()).isEqualTo(12345L);
        assertThat(loaded.feeAmount().cents()).as("手续费按 60bp 逐笔计算并落库").isEqualTo(74L);
        assertThat(loaded.createdAt()).isEqualTo(TestFixtures.NOW);
        assertThat(loaded.status()).isEqualTo(OrderStatus.CREATED);
    }

    @Test
    @DisplayName("插入：out_trade_no 唯一索引冲突转成 ORDER_DUPLICATED")
    void insertRejectsDuplicateOutTradeNo() {
        JdbcPaymentOrderRepository repository = repository();
        repository.insert(TestFixtures.newOrder("OT20261206000002", 1001L, 100L));

        assertThatThrownBy(() -> repository.insert(TestFixtures.newOrder("OT20261206000002", 1001L, 100L)))
            .isInstanceOf(DomainException.class)
            .satisfies(thrown -> assertThat(((DomainException) thrown).code()).isEqualTo(ErrorCodes.ORDER_DUPLICATED));
        assertThat(db.jdbc().queryForObject("SELECT COUNT(*) FROM payment_order", Long.class)).isEqualTo(1L);
    }

    @Test
    @DisplayName("乐观锁：同一版本号的第二个更新必须失败（不允许覆盖）")
    void optimisticLockRejectsStaleUpdate() {
        JdbcPaymentOrderRepository repository = repository();
        long id = repository.insert(TestFixtures.newOrder("OT20261206000003", 1001L, 500L));

        PaymentOrder first = repository.findById(id).orElseThrow();
        PaymentOrder second = repository.findById(id).orElseThrow();
        first.markPaid(Money.ofCents(500L), "4200OT20261206000003", OrderSource.CALLBACK, TestFixtures.NOW);
        second.markPaid(Money.ofCents(500L), "4200OT20261206000003", OrderSource.CALLBACK, TestFixtures.NOW);

        assertThat(repository.update(first)).as("先到者命中").isTrue();
        assertThat(repository.update(second)).as("迟到者基于过期版本，必须返回 false").isFalse();
        assertThat(repository.findById(id).orElseThrow().version()).isEqualTo(1);
        assertThat(db.jdbc().queryForObject("SELECT version FROM payment_order WHERE id = ?", Integer.class, id))
            .isEqualTo(1);
    }

    @Test
    @DisplayName("prepay_id：写入后可读回（V1 的 prepay_id 列必须映射）")
    void prepayIdRoundTrips() {
        JdbcPaymentOrderRepository repository = repository();
        PaymentOrder order = TestFixtures.newOrder("OT20261206000004", 1001L, 900L);
        repository.insert(order);

        order.markPrepayCreated("prepay-abc-123", OrderSource.CALLBACK, TestFixtures.NOW);
        assertThat(repository.update(order)).isTrue();

        PaymentOrder loaded = repository.findById(order.id()).orElseThrow();
        assertThat(loaded.prepayId()).isEqualTo("prepay-abc-123");
        assertThat(loaded.status()).isEqualTo(OrderStatus.PAYING);
    }

    @Test
    @DisplayName("状态流水：写入后按 id 升序可读回，且带操作人与 trace_id")
    void appendStateLogWritesOperatorAndTrace() {
        JdbcPaymentOrderRepository repository = repository();
        PaymentOrder order = TestFixtures.newOrder("OT20261206000005", 1001L, 700L);
        repository.insert(order);

        OrderStateTransition transition = order
            .markPaid(Money.ofCents(700L), "4200OT20261206000005", OrderSource.CALLBACK, TestFixtures.NOW)
            .orElseThrow();
        repository.appendStateLog(transition, "user-9", "0123456789abcdef0123456789abcdef");

        List<OrderStateTransition> logs = repository.findStateLogs(order.id());
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).from()).isEqualTo(OrderStatus.CREATED);
        assertThat(logs.get(0).to()).isEqualTo(OrderStatus.PAID);
        assertThat(logs.get(0).source()).isEqualTo(OrderSource.CALLBACK);
        assertThat(db.jdbc().queryForObject("SELECT operator_id FROM order_state_log WHERE order_id = ?",
            String.class, order.id())).isEqualTo("user-9");
        assertThat(db.jdbc().queryForObject("SELECT trace_id FROM order_state_log WHERE order_id = ?",
            String.class, order.id())).isEqualTo("0123456789abcdef0123456789abcdef");
    }

    @Test
    @DisplayName("游标分页：三页覆盖全部数据、无重复无遗漏、按 id 倒序")
    void cursorPaginationWalksAllRows() {
        JdbcPaymentOrderRepository repository = repository();
        List<Long> expected = new ArrayList<>();
        for (int index = 1; index <= 5; index++) {
            expected.add(repository.insert(
                TestFixtures.newOrder("OT2026120600010" + index, 1001L, 100L * index)));
        }
        expected.sort(Comparator.reverseOrder());

        List<Long> collected = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            CursorPage<PaymentOrder> page = repository.search(new PaymentOrderRepository.OrderQuery(
                true, List.of(), List.of(), List.of(), null, null, null, null, cursor, 2));
            page.items().forEach(item -> collected.add(item.id()));
            cursor = page.nextCursor();
            pages++;
        } while (cursor != null);

        assertThat(pages).isEqualTo(3);
        assertThat(collected).containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("数据范围：空集合返回空结果，allMerchants 才返回全量")
    void searchRespectsDataScope() {
        JdbcPaymentOrderRepository repository = repository();
        repository.insert(TestFixtures.newOrder("OT20261206000201", 1001L, 100L));
        repository.insert(TestFixtures.newOrder("OT20261206000202", 1002L, 100L));

        assertThat(repository.search(new PaymentOrderRepository.OrderQuery(
            false, List.of(), List.of(), List.of(), null, null, null, null, null, 10)).items())
            .as("空数据范围必须返回空，不能退化成查全表")
            .isEmpty();
        assertThat(repository.search(new PaymentOrderRepository.OrderQuery(
            false, List.of(1001L), List.of(), List.of(), null, null, null, null, null, 10)).items()).hasSize(1);
        assertThat(repository.search(new PaymentOrderRepository.OrderQuery(
            true, List.of(), List.of(), List.of(), null, null, null, null, null, 10)).items()).hasSize(2);
    }

    @Test
    @DisplayName("查询筛选：状态、时间窗口与单号精确匹配组合生效")
    void searchFiltersByStatusAndWindow() {
        JdbcPaymentOrderRepository repository = repository();
        long paidId = repository.insert(TestFixtures.paidOrder("OT20261206000301", 1001L, 300L));
        repository.insert(TestFixtures.newOrder("OT20261206000302", 1001L, 300L));

        CursorPage<PaymentOrder> page = repository.search(new PaymentOrderRepository.OrderQuery(
            true, List.of(), List.of(), List.of(OrderStatus.PAID),
            TestFixtures.NOW.minus(Duration.ofHours(1)), TestFixtures.NOW.plus(Duration.ofHours(1)),
            null, null, null, 10));
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).id()).isEqualTo(paidId);

        assertThat(repository.search(new PaymentOrderRepository.OrderQuery(
            true, List.of(), List.of(), List.of(), null, null, "OT20261206000302", null, null, 10)).items())
            .hasSize(1);
    }

    @Test
    @DisplayName("补偿扫描：PAYING 悬挂与已过期未支付两类候选")
    void findsStuckPayingAndExpiredUnpaid() {
        JdbcPaymentOrderRepository repository = repository();
        PaymentOrder expired = TestFixtures.order("OT20261206000401", 1001L, 100L)
            .expireAt(TestFixtures.NOW.minus(Duration.ofMinutes(1)))
            .build();
        repository.insert(expired);
        PaymentOrder paying = TestFixtures.newOrder("OT20261206000402", 1001L, 100L);
        repository.insert(paying);
        paying.markPrepayCreated("prepay-1", OrderSource.CALLBACK, TestFixtures.NOW);
        assertThat(repository.update(paying)).isTrue();

        assertThat(repository.findExpiredUnpaid(TestFixtures.NOW, 10))
            .extracting(PaymentOrder::outTradeNo).containsExactly("OT20261206000401");
        assertThat(repository.findStuckPaying(TestFixtures.NOW.plusSeconds(60), 10))
            .extracting(PaymentOrder::outTradeNo).containsExactly("OT20261206000402");
        assertThat(repository.findStuckPaying(TestFixtures.NOW.minusSeconds(60), 10)).isEmpty();
    }

    @Test
    @DisplayName("报表聚合：SQL 侧按 (商户, 门店, 状态) 分组")
    void aggregatesByMerchantStoreAndStatus() {
        JdbcPaymentOrderRepository repository = repository();
        repository.insert(TestFixtures.paidOrder("OT20261206000501", 1001L, 1000L));
        repository.insert(TestFixtures.paidOrder("OT20261206000502", 1001L, 2000L));
        repository.insert(TestFixtures.newOrder("OT20261206000503", 1001L, 500L));

        List<PaymentOrderRepository.OrderAggregateRow> rows = repository.aggregateByMerchant(
            TestFixtures.NOW.minus(Duration.ofHours(1)), TestFixtures.NOW.plus(Duration.ofHours(1)),
            List.of(1001L));

        assertThat(rows).hasSize(2);
        PaymentOrderRepository.OrderAggregateRow paidRow = rows.stream()
            .filter(row -> row.status() == OrderStatus.PAID).findFirst().orElseThrow();
        assertThat(paidRow.orderCount()).isEqualTo(2);
        assertThat(paidRow.amountSum()).isEqualTo(3000L);
        assertThat(paidRow.feeSum()).isEqualTo(18L);
        assertThat(repository.countByStatus(OrderStatus.PAID,
            TestFixtures.NOW.minus(Duration.ofHours(1)), TestFixtures.NOW.plus(Duration.ofHours(1)))).isEqualTo(2L);
        assertThat(repository.aggregateByMerchant(TestFixtures.NOW.minus(Duration.ofHours(1)),
            TestFixtures.NOW.plus(Duration.ofHours(1)), List.of())).isEmpty();
    }

    @Test
    @DisplayName("对账快照流：按 id 升序、只取已收款订单、分批翻页不丢行")
    void streamsPaidOrdersOfDay() {
        JdbcPaymentOrderRepository repository = repository();
        repository.insert(TestFixtures.paidOrder("OT20261206000601", 1001L, 100L));
        repository.insert(TestFixtures.newOrder("OT20261206000602", 1001L, 100L));
        repository.insert(TestFixtures.paidOrder("OT20261206000603", 1001L, 300L));
        repository.insert(TestFixtures.paidOrder("OT20261206000604", 1002L, 300L));

        Iterator<PaymentOrder> iterator = repository.streamPaidOrdersOfDay(1001L,
            TestFixtures.NOW.minus(Duration.ofHours(1)), TestFixtures.NOW.plus(Duration.ofHours(1)));
        List<String> tradeNos = new ArrayList<>();
        iterator.forEachRemaining(order -> tradeNos.add(order.outTradeNo()));

        assertThat(tradeNos).containsExactly("OT20261206000601", "OT20261206000603");
    }

    @Test
    @DisplayName("行锁读取：事务内可用 FOR UPDATE 读取，且读到的是最新提交值")
    void readsForUpdateInsideTransaction() {
        JdbcPaymentOrderRepository repository = repository();
        long id = repository.insert(TestFixtures.newOrder("OT20261206000701", 1001L, 100L));

        Optional<PaymentOrder> locked = db.tx().execute(status -> repository.findByIdForUpdate(id));
        assertThat(locked).isPresent();
        assertThat(locked.orElseThrow().version()).isZero();

        PaymentOrder updated = repository.findById(id).orElseThrow();
        updated.markPayFailed("用户取消", OrderSource.CALLBACK, TestFixtures.NOW);
        Boolean applied = db.tx().execute(status -> repository.update(updated));
        assertThat(applied).isTrue();
        assertThat(repository.findById(id).orElseThrow().status()).isEqualTo(OrderStatus.PAY_FAILED);
    }

    @Test
    @DisplayName("按单号读取：不存在时返回空而不是抛异常")
    void findByOutTradeNoReturnsEmptyWhenMissing() {
        assertThat(repository().findByOutTradeNo("OT20261206999999")).isEmpty();
    }

    @Test
    @DisplayName("时间往返：UTC 毫秒精度不漂移（含毫秒尾数）")
    void keepsMillisecondPrecision() {
        JdbcPaymentOrderRepository repository = repository();
        Instant precise = Instant.parse("2026-12-06T04:00:00.123Z");
        PaymentOrder order = TestFixtures.order("OT20261206000801", 1001L, 100L).createdAt(precise).build();
        repository.insert(order);

        assertThat(repository.findById(order.id()).orElseThrow().createdAt()).isEqualTo(precise);
    }
}
