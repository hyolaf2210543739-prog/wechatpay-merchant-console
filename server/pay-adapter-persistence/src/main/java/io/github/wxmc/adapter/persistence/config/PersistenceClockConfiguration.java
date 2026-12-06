package io.github.wxmc.adapter.persistence.config;

import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 持久化适配层的基础装配：只导出"时基"这一个 Bean。
 *
 * <p><b>为什么时钟要作为 Bean 注入而不是各处调 {@code Instant.now()}</b>：
 * 金额与时间相关的逻辑（乐观锁版本、审计链时间、对账窗口、令牌过期）在测试里必须能
 * 固定在某一时刻；否则用例只能靠 sleep 与容差断言，既慢又偶发失败。
 * 统一从 {@link Clock} 取时，测试注入 {@code Clock.fixed(...)} 就能精确复现边界。</p>
 *
 * <p>用 {@link ConditionalOnMissingBean} 而不是硬塞一个 Clock：应用层同样需要 Clock，
 * 上层（bootstrap）可能已经声明了一个带业务时区（Asia/Shanghai）的时钟，
 * 那种情况应以它为准，本模块不抢定义权。</p>
 */
@Configuration(proxyBeanMethods = false)
public class PersistenceClockConfiguration {

    /**
     * 默认时钟：UTC。
     *
     * <p>选 UTC 而不是系统默认时区，是为了让"库里存的时间"与"代码里算的时间"
     * 使用同一套参照；展示层再按 Asia/Shanghai 转换（企划书 8 / 13.7）。</p>
     */
    @Bean
    @ConditionalOnMissingBean(Clock.class)
    public Clock wxmcClock() {
        return Clock.systemUTC();
    }
}
