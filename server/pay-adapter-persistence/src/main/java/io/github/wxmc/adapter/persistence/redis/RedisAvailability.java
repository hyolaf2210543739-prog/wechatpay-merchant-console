package io.github.wxmc.adapter.persistence.redis;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redis 可用性探测与降级开关。
 *
 * <p><b>为什么需要它</b>：企划书 14.4 的降级预案要求"Redis 全挂时关缓存直查 DB、限流至 30%"，
 * 也就是说 Redis 是**性能设施，不是正确性设施**。如果每个 Redis 调用点都直接抛异常，
 * 一次 Redis 抖动就会让幂等、锁、队列、看板四条链路同时 500 —— 那正好是"缓存故障变成全站故障"。</p>
 *
 * <p>做法：构造期 ping 一次决定初始状态（连不上就当作不可用，但不阻止启动），
 * 运行期任何一次 Redis 操作失败都把状态置为不可用并告警。所有实现类在此之后
 * 自动走内存兜底。<b>代价</b>：多实例部署时，兜底后的幂等/锁只在单实例内有效，
 * 这在高并发下会退化成"可能重复执行"；因此这里降级是"保住可用性、牺牲一部分严格性"，
 * 且每次降级都会打 WARN 日志，运维必须按告警处理（P1）。</p>
 */
public final class RedisAvailability {

    private static final Logger LOG = LoggerFactory.getLogger(RedisAvailability.class);

    private final StringRedisTemplate template;
    private volatile boolean available;

    private RedisAvailability(StringRedisTemplate template, boolean available) {
        this.template = template;
        this.available = available;
    }

    /**
     * 构造并探测。
     *
     * @param template 可以为 {@code null}（例如未引入 Redis 客户端时），此时直接判定不可用
     */
    public static RedisAvailability probe(StringRedisTemplate template) {
        if (template == null || template.getConnectionFactory() == null) {
            LOG.warn("未配置 Redis 连接工厂，相关组件将使用进程内兜底实现（仅适用于单机部署）");
            return new RedisAvailability(null, false);
        }
        RedisAvailability availability = new RedisAvailability(template, false);
        availability.available = availability.ping(template);
        if (!availability.available) {
            LOG.warn("Redis 连接不可用，相关组件已降级为进程内兜底实现；请检查 wxmc.redis.* 配置");
        }
        return availability;
    }

    public boolean available() {
        return available;
    }

    /** 供实现类取模板（调用前必须先判 {@link #available()}）。 */
    public StringRedisTemplate template() {
        return template;
    }

    /**
     * 记录一次运行期失败并降级。
     *
     * @param component 组件名（只用于日志，不打印键值，避免把业务标识写进日志）
     */
    public void degrade(String component, RuntimeException cause) {
        if (available) {
            available = false;
            LOG.warn("组件 {} 访问 Redis 失败，已降级为进程内实现（跨实例语义将不再保证）: {}",
                component, cause.getClass().getSimpleName());
        }
    }

    private boolean ping(StringRedisTemplate candidate) {
        var factory = candidate.getConnectionFactory();
        if (factory == null) {
            // 只配了模板但没配连接工厂（如测试替身）：按"不可用"处理，走内存兜底
            return false;
        }
        try (RedisConnection connection = factory.getConnection()) {
            connection.ping();
            return true;
        } catch (RuntimeException ex) {
            LOG.warn("Redis ping 失败（不影响启动）: {}", ex.getClass().getSimpleName());
            return false;
        }
    }
}
