package io.github.wxmc.adapter.persistence.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.persistence.support.MutableClock;
import io.github.wxmc.adapter.persistence.support.TestFixtures;
import io.github.wxmc.application.port.EventQueue;
import io.github.wxmc.application.port.IdempotencyStore;
import io.github.wxmc.application.port.LiveMetricsCache;
import io.github.wxmc.domain.common.DomainException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 进程内兜底实现测试（幂等、锁、队列、指标、登录计数）。
 *
 * <p>这些实现是"Redis 挂了之后唯一还站着的东西"，因此它们自身的语义必须能独立成立：
 * 幂等要能挡住并发、队列未 ack 的消息超时后必须重投、锁拿不到要返回 null 而不是阻塞。</p>
 */
class InMemoryAdaptersTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-12-06");

    @Test
    @DisplayName("幂等：首次占位成功、重复请求返回占位、写结果后返回首次结果")
    void idempotencyReserveSaveAndRelease() {
        InMemoryIdempotencyStore store = new InMemoryIdempotencyStore(TestFixtures.FIXED_CLOCK);
        Duration ttl = Duration.ofHours(24);

        assertThat(store.tryReserve("key-1", "fp-1", ttl)).isEmpty();
        Optional<IdempotencyStore.StoredResponse> duplicated = store.tryReserve("key-1", "fp-1", ttl);
        assertThat(duplicated).isPresent();
        assertThat(duplicated.orElseThrow().status())
            .as("占位中的请求返回伪状态码 0，调用方据此判断'仍在处理中'")
            .isEqualTo(InMemoryIdempotencyStore.PENDING_STATUS);

        store.saveResponse("key-1", new IdempotencyStore.StoredResponse("fp-1", 200, "{\"code\":\"SUCCESS\"}"), ttl);
        IdempotencyStore.StoredResponse stored = store.tryReserve("key-1", "fp-1", ttl).orElseThrow();
        assertThat(stored.status()).isEqualTo(200);
        assertThat(stored.bodyJson()).contains("SUCCESS");

        store.release("key-1");
        assertThat(store.tryReserve("key-1", "fp-1", ttl)).as("释放后允许同 key 重试").isEmpty();
    }

    @Test
    @DisplayName("幂等：TTL 过期后同 key 可以重新占位")
    void idempotencyExpiresAfterTtl() {
        MutableClock clock = new MutableClock(TestFixtures.NOW);
        InMemoryIdempotencyStore store = new InMemoryIdempotencyStore(clock);

        assertThat(store.tryReserve("key-2", "fp", Duration.ofMinutes(5))).isEmpty();
        clock.advance(Duration.ofMinutes(6));

        assertThat(store.tryReserve("key-2", "fp", Duration.ofMinutes(5))).isEmpty();
    }

    @Test
    @DisplayName("幂等：并发占位只有一个成功")
    void idempotencyIsAtomicUnderConcurrency() throws Exception {
        InMemoryIdempotencyStore store = new InMemoryIdempotencyStore(TestFixtures.FIXED_CLOCK);
        AtomicInteger reserved = new AtomicInteger();
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            for (int index = 0; index < threads; index++) {
                executor.submit(() -> {
                    try {
                        start.await();
                        if (store.tryReserve("shared-key", "fp", Duration.ofMinutes(10)).isEmpty()) {
                            reserved.incrementAndGet();
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            start.countDown();
        } finally {
            executor.shutdown();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(reserved.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("锁：拿不到返回 null，能拿到则执行并释放；等待超时抛业务异常")
    void lockRegistrySemantics() {
        InMemoryLockRegistry registry = new InMemoryLockRegistry();
        Duration lease = Duration.ofSeconds(5);

        String first = registry.tryWithLock("reconcile:2026-12-05", lease, () -> "done");
        assertThat(first).isEqualTo("done");

        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> registry.withLock("reconcile:2026-12-06", lease, Duration.ofSeconds(1), () -> {
            holding.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return "held";
        }));
        holder.start();
        try {
            assertThat(holding.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(registry.tryWithLock("reconcile:2026-12-06", lease, () -> "should-not-run"))
                .as("锁被占用时 tryWithLock 必须返回 null").isNull();
            assertThatThrownBy(() -> registry.withLock("reconcile:2026-12-06", lease,
                Duration.ofMillis(50), () -> "should-not-run"))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("获取锁超时");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            release.countDown();
            try {
                holder.join(5000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        assertThat(registry.tryWithLock("reconcile:2026-12-06", lease, () -> "free-again"))
            .as("释放后应可再次获取").isEqualTo("free-again");
    }

    @Test
    @DisplayName("队列：未 ack 的消息在可见性超时后重新投递，ack 后不再投递")
    void eventQueueRedeliversUnackedMessages() {
        MutableClock clock = new MutableClock(TestFixtures.NOW);
        InMemoryEventQueue queue = new InMemoryEventQueue(clock);
        queue.publish("notify", "payload-1");
        queue.publish("notify", "payload-2");

        List<EventQueue.EventMessage> firstBatch = queue.poll("notify", "group", 10, Duration.ofSeconds(30));
        assertThat(firstBatch).hasSize(2);
        assertThat(queue.pendingCount("notify")).isZero();
        assertThat(queue.poll("notify", "group", 10, Duration.ofSeconds(30)))
            .as("未 ack 且未超时的消息不会被重复投递").isEmpty();

        clock.advance(Duration.ofSeconds(31));
        List<EventQueue.EventMessage> redelivered = queue.poll("notify", "group", 10, Duration.ofSeconds(30));
        assertThat(redelivered).extracting(EventQueue.EventMessage::payload)
            .containsExactly("payload-1", "payload-2");

        queue.ack("notify", "group", redelivered.get(0).id());
        clock.advance(Duration.ofSeconds(31));
        List<EventQueue.EventMessage> afterAck = queue.poll("notify", "group", 10, Duration.ofSeconds(30));
        assertThat(afterAck).extracting(EventQueue.EventMessage::payload)
            .as("已 ack 的消息不再重投").containsExactly("payload-2");
    }

    @Test
    @DisplayName("队列：poll 条数上限与空 topic 都安全")
    void eventQueueHonoursLimit() {
        InMemoryEventQueue queue = new InMemoryEventQueue(TestFixtures.FIXED_CLOCK);
        for (int index = 0; index < 5; index++) {
            queue.publish("order", "payload-" + index);
        }

        assertThat(queue.poll("order", "group", 2, Duration.ofSeconds(30))).hasSize(2);
        assertThat(queue.poll("unknown-topic", "group", 2, Duration.ofSeconds(30))).isEmpty();
        assertThat(queue.poll("order", "group", 0, Duration.ofSeconds(30))).isEmpty();
        assertThat(queue.pendingCount("order")).isEqualTo(3);
    }

    @Test
    @DisplayName("实时指标：商户维度与门店维度分别累加，互不影响")
    void liveMetricsAccumulate() {
        InMemoryLiveMetricsCache cache = new InMemoryLiveMetricsCache();

        cache.addPaid(9001L, null, TODAY, 10_000L, 60L);
        cache.addPaid(9001L, null, TODAY, 5_000L, 30L);
        cache.addPaid(9001L, 7L, TODAY, 1_000L, 6L);
        cache.addRefund(9001L, null, TODAY, 2_000L);

        LiveMetricsCache.Snapshot merchant = cache.snapshot(9001L, null, TODAY);
        assertThat(merchant.paidAmountCents()).isEqualTo(15_000L);
        assertThat(merchant.feeCents()).isEqualTo(90L);
        assertThat(merchant.paidCount()).isEqualTo(2);
        assertThat(merchant.refundAmountCents()).isEqualTo(2_000L);
        assertThat(merchant.refundCount()).isEqualTo(1);

        LiveMetricsCache.Snapshot store = cache.snapshot(9001L, 7L, TODAY);
        assertThat(store.paidAmountCents()).isEqualTo(1_000L);
        assertThat(cache.snapshot(9001L, 8L, TODAY)).isEqualTo(LiveMetricsCache.Snapshot.empty());

        cache.evictBefore(TODAY.plusDays(1));
        assertThat(cache.snapshot(9001L, null, TODAY)).isEqualTo(LiveMetricsCache.Snapshot.empty());
    }

    @Test
    @DisplayName("登录失败计数：固定窗口内累加、锁定状态可查、成功后清零")
    void loginAttemptsCountAndLock() {
        MutableClock clock = new MutableClock(TestFixtures.NOW);
        InMemoryLoginAttemptStore store = new InMemoryLoginAttemptStore(clock);
        Duration window = Duration.ofMinutes(15);

        assertThat(store.recordFailure("alice", "10.0.0.1", window)).isEqualTo(1);
        assertThat(store.recordFailure("alice", "10.0.0.1", window)).isEqualTo(2);
        assertThat(store.countByIp("10.0.0.1")).isEqualTo(2);
        assertThat(store.isLocked("alice")).isFalse();

        store.lock("alice", Duration.ofMinutes(15));
        assertThat(store.isLocked("alice")).isTrue();

        store.clear("alice", "10.0.0.1");
        assertThat(store.countByUsername("alice")).isZero();
        assertThat(store.countByIp("10.0.0.1")).isZero();
        assertThat(store.isLocked("alice")).isFalse();

        store.recordFailure("bob", "10.0.0.2", window);
        store.lock("bob", Duration.ofMinutes(15));
        clock.advance(Duration.ofMinutes(16));
        assertThat(store.isLocked("bob")).as("锁到期自动失效").isFalse();
        assertThat(store.countByUsername("bob")).as("失败计数窗口到期归零").isZero();
    }
}
