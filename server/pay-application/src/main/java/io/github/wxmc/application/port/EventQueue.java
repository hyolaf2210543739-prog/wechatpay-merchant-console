package io.github.wxmc.application.port;

import java.time.Duration;

/**
 * 异步事件队列端口（默认 Redis Stream，可替换 RabbitMQ —— 企划书 5.2）。
 *
 * <p>回调链路在落库后立即入队并返回 200，业务处理绝不在回调线程里做。</p>
 */
public interface EventQueue {

    void publish(String topic, String payload);

    /**
     * 拉取一批事件（消费者由定时器驱动）。
     */
    java.util.List<EventMessage> poll(String topic, String consumerGroup, int maxCount, Duration visibilityTimeout);

    void ack(String topic, String consumerGroup, String messageId);

    /**
     * 队列消息。
     */
    record EventMessage(String id, String topic, String payload) {
    }
}
