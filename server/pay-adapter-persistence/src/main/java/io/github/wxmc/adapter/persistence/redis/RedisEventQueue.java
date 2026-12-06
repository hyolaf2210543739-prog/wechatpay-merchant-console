package io.github.wxmc.adapter.persistence.redis;

import io.github.wxmc.adapter.persistence.memory.InMemoryEventQueue;
import io.github.wxmc.application.port.EventQueue;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;

/**
 * Redis Stream 实现的事件队列（消费者组 + ack），Redis 不可用时降级为进程内队列。
 *
 * <p><b>为什么用 Stream 而不是 List</b>：回调网关只做"落库 + 入队 + 返回 200"，
 * 业务处理靠消费者异步做。List 的 {@code RPOP} 一出队消息就没了，消费者崩了消息即丢；
 * Stream 的消费组会保留未 ack 的消息，并用 {@code XAUTOCLAIM}/可见性超时把它们重新投递，
 * 这是"回调处理绝不能丢"的最低要求（企划书 5.3 第 1 条）。</p>
 *
 * <p><b>为什么消费者名带主机名与随机后缀</b>：名字固定会让重启发的新实例"继承"旧实例
 * 的 pending 列表，看起来消息没丢、实际却没人处理；带上随机后缀后，旧 pending 需要靠
 * 显式的重新投递策略收敛，行为可观测、可告警。</p>
 */
public final class RedisEventQueue implements EventQueue {

    private static final Logger LOG = LoggerFactory.getLogger(RedisEventQueue.class);

    private static final String KEY_PREFIX = "wxmc:queue:";
    private static final String PAYLOAD_FIELD = "payload";
    private static final Duration READ_BLOCK = Duration.ofMillis(500);

    private final RedisAvailability redis;
    private final InMemoryEventQueue fallback;
    private final String consumerName;

    public RedisEventQueue(RedisAvailability redis, InMemoryEventQueue fallback) {
        this.redis = redis;
        this.fallback = fallback;
        this.consumerName = resolveConsumerName();
    }

    @Override
    public void publish(String topic, String payload) {
        if (!redis.available()) {
            fallback.publish(topic, payload);
            return;
        }
        try {
            redis.template().opsForStream().add(StreamRecords.newRecord()
                .in(key(topic))
                .ofMap(Map.of(PAYLOAD_FIELD, payload)));
        } catch (RuntimeException ex) {
            redis.degrade("事件队列", ex);
            fallback.publish(topic, payload);
        }
    }

    @Override
    @SuppressWarnings({"unchecked", "varargs"})
    public List<EventMessage> poll(String topic, String consumerGroup, int maxCount, Duration visibilityTimeout) {
        if (maxCount <= 0) {
            return List.of();
        }
        if (!redis.available()) {
            return fallback.poll(topic, consumerGroup, maxCount, visibilityTimeout);
        }
        try {
            ensureGroup(topic, consumerGroup);
            List<MapRecord<String, Object, Object>> records = redis.template().opsForStream().read(
                Consumer.from(consumerGroup, consumerName),
                StreamReadOptions.empty().count(maxCount).block(READ_BLOCK),
                StreamOffset.create(key(topic), ReadOffset.lastConsumed()));
            if (records == null || records.isEmpty()) {
                return List.of();
            }
            List<EventMessage> messages = new ArrayList<>(records.size());
            for (MapRecord<String, Object, Object> record : records) {
                Object payload = record.getValue().get(PAYLOAD_FIELD);
                messages.add(new EventMessage(record.getId().getValue(), topic,
                    payload == null ? null : String.valueOf(payload)));
            }
            return messages;
        } catch (RuntimeException ex) {
            redis.degrade("事件队列", ex);
            return fallback.poll(topic, consumerGroup, maxCount, visibilityTimeout);
        }
    }

    @Override
    public void ack(String topic, String consumerGroup, String messageId) {
        if (!redis.available()) {
            fallback.ack(topic, consumerGroup, messageId);
            return;
        }
        try {
            redis.template().opsForStream().acknowledge(key(topic), consumerGroup, messageId);
        } catch (RuntimeException ex) {
            redis.degrade("事件队列", ex);
            fallback.ack(topic, consumerGroup, messageId);
        }
    }

    /** 供测试/运维展示当前消费者名。 */
    public String consumerName() {
        return consumerName;
    }

    private void ensureGroup(String topic, String consumerGroup) {
        try {
            redis.template().opsForStream().createGroup(key(topic), ReadOffset.from("0"), consumerGroup);
        } catch (RuntimeException alreadyExistsOrMissingStream) {
            // 组已存在（BUSYGROUP）是正常路径；stream 尚不存在说明还没人 publish 过，本轮拉空即可
            LOG.debug("创建消费组跳过: topic={}, group={}", topic, consumerGroup);
        }
    }

    private static String key(String topic) {
        return KEY_PREFIX + topic;
    }

    private static String resolveConsumerName() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (RuntimeException | java.net.UnknownHostException ex) {
            host = "unknown-host";
        }
        return host + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** 供 Redis Stream 直接读的原始记录类型（避免上层依赖 Spring Data 类型）。 */
    static RecordId rawRecordId(String value) {
        return RecordId.of(value);
    }
}
