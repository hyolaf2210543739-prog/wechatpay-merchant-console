package io.github.wxmc.bootstrap;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 应用入口。
 *
 * <p>六边形架构的装配点在这里：{@code io.github.wxmc} 下的适配器（persistence / wechat / web）
 * 由组件扫描发现，应用层（application）的用例由 {@code CoreBeansConfiguration} 显式装配。
 * 应用层与领域层<b>不依赖 Spring 注解</b>，因此可以脱离容器做纯单测。</p>
 */
@SpringBootApplication(scanBasePackages = "io.github.wxmc")
@EnableScheduling
public class WxmcApplication {

    public static void main(String[] args) {
        SpringApplication.run(WxmcApplication.class, args);
    }
}
