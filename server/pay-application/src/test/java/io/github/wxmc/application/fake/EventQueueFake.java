package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.EventQueue;
import io.github.wxmc.application.port.IdempotencyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 异步队列 + 幂等存储的替身。
 *
 * <p>队列的语义要点：{@code publish} 成功返回后消息必须真的可被 poll 到，
 * 否则"回调落库后立即入队"这条断言就是空的；{@code ack} 之后不可再被 poll 到，
 * 否则补偿任务会无限重复处理同一条回调。</p>
 */
public final class EventQueueFake implements EventQueue {

    private final Map<String, LinkedList<EventMessage>> pendingByTopic = new LinkedHashMap<>();
    private final Map<String, List<EventMessage>> inFlight = new LinkedHashMap<>();
    private final List<EventMessage> published = new ArrayList<>();
    private long sequence;
    public boolean failOnPublish;

    @Override
    public void publish(String topic, String payload) {
        if (failOnPublish) {
            throw new IllegalStateException("队列不可用");
        }
        EventMessage message = new EventMessage("msg-" + (++sequence), topic, payload);
        published.add(message);
        pendingByTopic.computeIfAbsent(topic, key -> new LinkedList<>()).add(message);
    }

    @Override
    public List<EventMessage> poll(String topic, String consumerGroup, int maxCount,
                                   Duration visibilityTimeout) {
        LinkedList<EventMessage> queue = pendingByTopic.computeIfAbsent(topic, key -> new LinkedList<>());
        List<EventMessage> batch = new ArrayList<>();
        while (!queue.isEmpty() && batch.size() < maxCount) {
            EventMessage message = queue.poll();
            batch.add(message);
            inFlight.computeIfAbsent(topic, key -> new ArrayList<>()).add(message);
        }
        return batch;
    }

    @Override
    public void ack(String topic, String consumerGroup, String messageId) {
        List<EventMessage> inflight = inFlight.get(topic);
        if (inflight != null) {
            inflight.removeIf(message -> message.id().equals(messageId));
        }
    }

    public List<EventMessage> published() {
        return List.copyOf(published);
    }

    public int inFlightCount(String topic) {
        return inFlight.getOrDefault(topic, List.of()).size();
    }

    public List<String> payloads(String topic) {
        return published.stream().filter(message -> message.topic().equals(topic))
            .map(EventMessage::payload).toList();
    }

    /** {@code Idempotency-Key} 存储的内存实现：同 key 同指纹复用，同 key 不同指纹由调用方判冲突。 */
    public static final class Idempotency implements IdempotencyStore {

        private final Map<String, StoredResponse> responses = new LinkedHashMap<>();

        @Override
        public Optional<StoredResponse> tryReserve(String key, String requestFingerprint, Duration ttl) {
            StoredResponse existing = responses.get(key);
            if (existing != null) {
                return Optional.of(existing);
            }
            // 真实实现是 SETNX：抢到就写占位（带指纹），抢不到就返回已有响应
            responses.put(key, new StoredResponse(requestFingerprint, 0, null));
            return Optional.empty();
        }

        @Override
        public void saveResponse(String key, StoredResponse response, Duration ttl) {
            responses.put(key, response);
        }

        @Override
        public void release(String key) {
            responses.remove(key);
        }

        public boolean contains(String key) {
            return responses.containsKey(key);
        }
    }
}
