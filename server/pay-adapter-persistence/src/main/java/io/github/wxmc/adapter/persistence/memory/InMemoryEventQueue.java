package io.github.wxmc.adapter.persistence.memory;

import io.github.wxmc.application.port.EventQueue;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程内事件队列（Redis 不可用时的兜底，也用于单机部署与测试）。
 *
 * <p><b>为什么还要模拟"可见性超时"与 ack</b>：端口契约里 {@code poll} 拉出来的消息
 * 必须显式 {@code ack} 才算消费完成，否则超时后要能被重新投递。如果兜底实现做成
 * "拉走即删除"，那么回调处理到一半进程重启就会静默丢消息——而这正是队列存在的意义。
 * 所以这里保留了 in-flight 表与截止时刻，语义与 Redis Stream 的 PEL 对齐。</p>
 *
 * <p><b>代价</b>：消息只在内存里，进程退出即丢失；因此它只适合"单机 + 可重放"的场景，
 * 生产多实例请务必启用 Redis（{@code wxmc.redis.enabled=true}）。</p>
 */
public final class InMemoryEventQueue implements EventQueue {

    private final Map<String, TopicState> topics = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemoryEventQueue(Clock clock) {
        this.clock = clock;
    }

    @Override
    public void publish(String topic, String payload) {
        TopicState state = topics.computeIfAbsent(topic, key -> new TopicState());
        synchronized (state) {
            state.pending.addLast(new Raw(UUID.randomUUID().toString(), topic, payload, clock.instant()));
        }
    }

    @Override
    public List<EventMessage> poll(String topic, String consumerGroup, int maxCount, Duration visibilityTimeout) {
        if (maxCount <= 0) {
            return List.of();
        }
        TopicState state = topics.computeIfAbsent(topic, key -> new TopicState());
        Instant now = clock.instant();
        List<EventMessage> batch = new ArrayList<>(Math.min(maxCount, 64));
        synchronized (state) {
            requeueExpired(state, now);
            for (int i = 0; i < maxCount && !state.pending.isEmpty(); i++) {
                Raw raw = state.pending.pollFirst();
                state.inFlight.put(raw.id(), raw.redelivered(now.plus(visibilityTimeout)));
                batch.add(new EventMessage(raw.id(), raw.topic(), raw.payload()));
            }
        }
        return batch;
    }

    @Override
    public void ack(String topic, String consumerGroup, String messageId) {
        TopicState state = topics.get(topic);
        if (state == null) {
            return;
        }
        synchronized (state) {
            state.inFlight.remove(messageId);
        }
    }

    /** 待处理消息数（诊断/测试用）。 */
    public int pendingCount(String topic) {
        TopicState state = topics.get(topic);
        if (state == null) {
            return 0;
        }
        synchronized (state) {
            return state.pending.size();
        }
    }

    private void requeueExpired(TopicState state, Instant now) {
        Iterator<Map.Entry<String, Raw>> iterator = state.inFlight.entrySet().iterator();
        while (iterator.hasNext()) {
            Raw raw = iterator.next().getValue();
            if (!raw.visibleAt().isAfter(now)) {
                state.pending.addLast(raw);
                iterator.remove();
            }
        }
    }

    /** 单个 topic 的队列状态。 */
    private static final class TopicState {
        private final Deque<Raw> pending = new ArrayDeque<>();
        private final Map<String, Raw> inFlight = new LinkedHashMap<>();
    }

    /** 内部消息（可见时刻用于实现可见性超时重投）。 */
    private record Raw(String id, String topic, String payload, Instant visibleAt) {

        private Raw redelivered(Instant nextVisibleAt) {
            return new Raw(id, topic, payload, nextVisibleAt);
        }
    }
}
