package io.github.wxmc.bootstrap.config;

import io.github.wxmc.adapter.web.security.AuditContexts;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 客户端 IP 解析策略初始化。
 *
 * <p>只有在 Nginx / 云负载均衡后面、且代理会<b>覆写</b> {@code X-Forwarded-For} 时才允许信任该头；
 * 否则任何人都能伪造 IP 绕过限流、污染审计日志（企划书 11.6 A01）。</p>
 *
 * <p>这里是"启动即定策略"而不是每次请求读配置：让这个安全开关的行为在进程生命周期内稳定，
 * 也避免热更新把线上从"安全"切到"不安全"。</p>
 */
@Component
public class ProxyTrustInitializer {

    private static final Logger LOG = LoggerFactory.getLogger(ProxyTrustInitializer.class);

    private final boolean trustForwardedHeaders;

    public ProxyTrustInitializer(
        @Value("${wxmc.security.trust-forwarded-headers:false}") boolean trustForwardedHeaders) {
        this.trustForwardedHeaders = trustForwardedHeaders;
    }

    @PostConstruct
    void apply() {
        AuditContexts.setTrustForwardedHeaders(trustForwardedHeaders);
        if (trustForwardedHeaders) {
            LOG.info("已启用 X-Forwarded-For 信任：请确认前置代理会覆写该头，否则限流与审计 IP 可被伪造");
        } else {
            LOG.info("未信任 X-Forwarded-For：直接使用 remoteAddr（裸跑或未配置代理时的安全默认）");
        }
    }
}
