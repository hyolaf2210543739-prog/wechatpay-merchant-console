package io.github.wxmc.adapter.persistence.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.persistence.support.RepositoryTestSupport;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.application.port.CursorPage;
import io.github.wxmc.application.port.RefundOrderRepository;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import io.github.wxmc.domain.money.Money;
import io.github.wxmc.domain.order.PaymentOrder;
import io.github.wxmc.domain.refund.RefundOrder;
import io.github.wxmc.domain.refund.RefundStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link JdbcRefundOrderRepository} 集成测试。
 *
 * <p>重点是"在途退款金额统计"：并发提交退款时，若只统计已成功的退款，
 * 两笔在途退款会各自通过余额校验，最终退超（资损）。这条用例锁住的正是这个语义。</p>
 */
class RefundOrderRepositoryTest extends RepositoryTestSupport {

    private static final long MERCHANT_ID = 2001L;

    private JdbcRefundOrderRepository repository() {
        return new JdbcRefundOrderRepository(db.dataSource(), TestFixtures.FIXED_CLOCK);
    }

    private PaymentOrder insertPaidOrder(String outTradeNo, long amountCents) {
        PaymentOrder order = TestFixtures.paidOrder(outTradeNo, MERCHANT_ID, amountCents);
        new JdbcPaymentOrderRepository(db.dataSource(), TestFixtures.FIXED_CLOCK, cipher).insert(order);
        return order;
    }

    @Test
    @DisplayName("插入：归属从支付单继承，requires_approval 与 operator_id 落库")
    void insertInheritsMerchantFromPaymentOrder() {
        PaymentOrder order = insertPaidOrder("OT20261206100001", 10_000L);
        JdbcRefundOrderRepository repository = repository();

        RefundOrder refund = TestFixtures.refund("RF20261206000001", order, 3_000L)
            .requiresApproval(true).build();
        long id = repository.insert(refund);

        assertThat(id).isPositive();
        assertThat(refund.id()).isEqualTo(id);
        assertThat(db.jdbc().queryForObject("SELECT merchant_id FROM refund_order WHERE id = ?", Long.class, id))
            .as("退款单归属必须来自支付单，而不是调用方传入").isEqualTo(MERCHANT_ID);
        assertThat(db.jdbc().queryForObject("SELECT requires_approval FROM refund_order WHERE id = ?",
            Boolean.class, id)).isTrue();
        RefundOrder loaded = repository.findById(id).orElseThrow();
        assertThat(loaded.status()).isEqualTo(RefundStatus.CREATED);
        assertThat(loaded.operatorId()).isEqualTo("user-1");
        assertThat(loaded.amount().cents()).isEqualTo(3_000L);
    }

    @Test
    @DisplayName("插入：重复 out_refund_no 转成 REFUND_DUPLICATED；支付单不存在转成 ORDER_NOT_FOUND")
    void insertRejectsDuplicatesAndOrphans() {
        PaymentOrder order = insertPaidOrder("OT20261206100002", 10_000L);
        JdbcRefundOrderRepository repository = repository();
        repository.insert(TestFixtures.refund("RF20261206000002", order, 1_000L).build());

        assertThatThrownBy(() -> repository.insert(TestFixtures.refund("RF20261206000002", order, 1_000L).build()))
            .isInstanceOf(DomainException.class)
            .satisfies(thrown -> assertThat(((DomainException) thrown).code()).isEqualTo(ErrorCodes.REFUND_DUPLICATED));

        RefundOrder orphan = RefundOrder.builder()
            .outRefundNo("RF20261206000003")
            .paymentOrderId(999_999L)
            .outTradeNo("OT20261206999999")
            .amount(Money.ofCents(100L))
            .createdAt(TestFixtures.NOW)
            .build();
        assertThatThrownBy(() -> repository.insert(orphan))
            .isInstanceOf(DomainException.class)
            .satisfies(thrown -> assertThat(((DomainException) thrown).code()).isEqualTo(ErrorCodes.ORDER_NOT_FOUND));
    }

    @Test
    @DisplayName("在途退款统计：只算 CREATED/PROCESSING，成功与失败不计入")
    void countsOnlyInFlightRefunds() {
        PaymentOrder order = insertPaidOrder("OT20261206100003", 10_000L);
        JdbcRefundOrderRepository repository = repository();
        repository.insert(TestFixtures.refund("RF20261206000004", order, 1_500L).build());
        repository.insert(TestFixtures.refund("RF20261206000005", order, 2_500L).build());
        RefundOrder succeeded = TestFixtures.refund("RF20261206000006", order, 3_000L).build();
        repository.insert(succeeded);
        succeeded.markSuccess("5000RF20261206000006", TestFixtures.NOW);
        assertThat(repository.update(succeeded)).isTrue();
        RefundOrder failed = TestFixtures.refund("RF20261206000007", order, 4_000L).build();
        repository.insert(failed);
        failed.markFailed("NOT_ENOUGH", TestFixtures.NOW);
        assertThat(repository.update(failed)).isTrue();

        List<RefundOrder> inFlight = repository.findInFlightByPaymentOrderId(order.id());
        assertThat(inFlight).extracting(RefundOrder::outRefundNo)
            .containsExactly("RF20261206000004", "RF20261206000005");
        long inFlightSum = inFlight.stream().mapToLong(item -> item.amount().cents()).sum();
        assertThat(inFlightSum).as("在途合计 = 1500 + 2500").isEqualTo(4_000L);
    }

    @Test
    @DisplayName("待提交：需要复核的单在复核通过前不进入提交队列")
    void pendingSubmitSkipsRefundsAwaitingApproval() {
        PaymentOrder order = insertPaidOrder("OT20261206100004", 10_000L);
        JdbcRefundOrderRepository repository = repository();
        repository.insert(TestFixtures.refund("RF20261206000008", order, 1_000L).build());
        RefundOrder needsApproval = TestFixtures.refund("RF20261206000009", order, 6_000L)
            .requiresApproval(true).build();
        repository.insert(needsApproval);

        assertThat(repository.findPendingSubmit(10)).extracting(RefundOrder::outRefundNo)
            .containsExactly("RF20261206000008");

        needsApproval.approve("user-2", TestFixtures.NOW);
        assertThat(repository.update(needsApproval)).isTrue();
        assertThat(repository.findPendingSubmit(10)).extracting(RefundOrder::outRefundNo)
            .containsExactly("RF20261206000008", "RF20261206000009");
        assertThat(repository.findById(needsApproval.id()).orElseThrow().approvedBy()).isEqualTo("user-2");
    }

    @Test
    @DisplayName("乐观锁：过期版本更新失败，状态与渠道单号保持先写者的值")
    void optimisticLockProtectsStateTransitions() {
        PaymentOrder order = insertPaidOrder("OT20261206100005", 10_000L);
        JdbcRefundOrderRepository repository = repository();
        long id = repository.insert(TestFixtures.refund("RF20261206000010", order, 2_000L).build());

        RefundOrder first = repository.findById(id).orElseThrow();
        RefundOrder stale = repository.findById(id).orElseThrow();
        first.markSuccess("5000A", TestFixtures.NOW);
        stale.markSuccess("5000B", TestFixtures.NOW);

        assertThat(repository.update(first)).isTrue();
        assertThat(repository.update(stale)).isFalse();
        RefundOrder stored = repository.findById(id).orElseThrow();
        assertThat(stored.channelRefundId()).isEqualTo("5000A");
        assertThat(stored.finishedAt()).isEqualTo(TestFixtures.NOW);
    }

    @Test
    @DisplayName("风控统计：按操作人与时间窗口统计笔数与金额")
    void statsByOperator() {
        PaymentOrder order = insertPaidOrder("OT20261206100006", 20_000L);
        JdbcRefundOrderRepository repository = repository();
        repository.insert(TestFixtures.refund("RF20261206000011", order, 1_000L).build());
        repository.insert(TestFixtures.refund("RF20261206000012", order, 2_000L).build());
        repository.insert(TestFixtures.refund("RF20261206000013", order, 4_000L)
            .operatorId("user-2").build());

        RefundOrderRepository.RefundStat stat = repository.statByOperator("user-1",
            TestFixtures.NOW.minus(Duration.ofHours(1)), TestFixtures.NOW.plus(Duration.ofHours(1)));
        assertThat(stat.count()).isEqualTo(2);
        assertThat(stat.amountSum()).isEqualTo(3_000L);
        assertThat(repository.countByPaymentOrder(order.id(),
            TestFixtures.NOW.minus(Duration.ofHours(1)), TestFixtures.NOW.plus(Duration.ofHours(1)))).isEqualTo(3L);
        assertThat(repository.countByStatus(RefundStatus.CREATED,
            TestFixtures.NOW.minus(Duration.ofHours(1)), TestFixtures.NOW.plus(Duration.ofHours(1)))).isEqualTo(3L);
    }

    @Test
    @DisplayName("游标分页与数据范围：空范围返回空、指定商户可翻页")
    void searchWithCursorAndScope() {
        PaymentOrder order = insertPaidOrder("OT20261206100007", 20_000L);
        JdbcRefundOrderRepository repository = repository();
        repository.insert(TestFixtures.refund("RF20261206000014", order, 1_000L).build());
        repository.insert(TestFixtures.refund("RF20261206000015", order, 1_000L).build());
        repository.insert(TestFixtures.refund("RF20261206000016", order, 1_000L).build());

        assertThat(repository.search(new RefundOrderRepository.RefundQuery(
            false, List.of(), List.of(), null, null, null, null, null, 10)).items()).isEmpty();

        CursorPage<RefundOrder> firstPage = repository.search(new RefundOrderRepository.RefundQuery(
            false, List.of(MERCHANT_ID), List.of(), null, null, null, null, null, 2));
        assertThat(firstPage.items()).hasSize(2);
        assertThat(firstPage.nextCursor()).isNotNull();
        CursorPage<RefundOrder> secondPage = repository.search(new RefundOrderRepository.RefundQuery(
            false, List.of(MERCHANT_ID), List.of(), null, null, null, null, firstPage.nextCursor(), 2));
        assertThat(secondPage.items()).hasSize(1);
        assertThat(secondPage.nextCursor()).isNull();
    }

    @Test
    @DisplayName("报表聚合：只统计 SUCCESS 且在窗口内完成的退款，按 (商户, 门店) 分组")
    void aggregatesSuccessfulRefundsForReports() {
        PaymentOrder order = insertPaidOrder("OT20261206100008", 30_000L);
        JdbcRefundOrderRepository repository = repository();
        RefundOrder successA = TestFixtures.refund("RF20261206000017", order, 1_000L).build();
        RefundOrder successB = TestFixtures.refund("RF20261206000018", order, 2_500L).build();
        RefundOrder failed = TestFixtures.refund("RF20261206000019", order, 9_000L).build();
        repository.insert(successA);
        repository.insert(successB);
        repository.insert(failed);
        successA.markSuccess("5000A17", TestFixtures.NOW);
        successB.markSuccess("5000B18", TestFixtures.NOW);
        failed.markFailed("CHANNEL_ERROR", TestFixtures.NOW);
        repository.update(successA);
        repository.update(successB);
        repository.update(failed);

        List<RefundOrderRepository.RefundAggregateRow> rows = repository.aggregateSuccessByMerchant(
            TestFixtures.NOW.minus(Duration.ofHours(1)), TestFixtures.NOW.plus(Duration.ofHours(1)),
            List.of(MERCHANT_ID));
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).refundCount()).isEqualTo(2);
        assertThat(rows.get(0).amountSum()).isEqualTo(3_500L);
        assertThat(repository.aggregateSuccessByMerchant(Instant.EPOCH, Instant.EPOCH, List.of(MERCHANT_ID)))
            .as("窗口外不统计").isEmpty();
    }

    @Test
    @DisplayName("行锁读取 + 主动查询补偿候选（PROCESSING 超时）")
    void forUpdateAndStuckProcessing() {
        PaymentOrder order = insertPaidOrder("OT20261206100009", 10_000L);
        JdbcRefundOrderRepository repository = repository();
        RefundOrder refund = TestFixtures.refund("RF20261206000020", order, 1_000L).build();
        long id = repository.insert(refund);

        java.util.Optional<RefundOrder> lockedRow = db.tx()
            .execute(status -> repository.findByIdForUpdate(id));
        assertThat(lockedRow).isPresent();
        RefundOrder processing = lockedRow.orElseThrow();
        processing.markProcessing();
        assertThat(repository.update(processing)).isTrue();

        assertThat(repository.findStuckProcessing(TestFixtures.NOW.plus(Duration.ofMinutes(5)), 10))
            .extracting(RefundOrder::outRefundNo).containsExactly("RF20261206000020");
    }
}
