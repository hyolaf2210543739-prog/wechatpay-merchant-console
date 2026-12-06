package io.github.wxmc.adapter.web.web;

import io.github.wxmc.adapter.web.security.MpAuthInterceptor;
import io.github.wxmc.adapter.web.security.PermissionInterceptor;
import io.github.wxmc.application.port.MpSessionTokenPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * MVC 装配：管理端权限拦截 + 小程序端令牌拦截。
 *
 * <p>两套拦截器路径严格不重叠：管理端在 {@code /api/v1/**}（除 public），
 * 小程序端只在 {@code /api/v1/public/orders*}——把"能访问什么"收敛在路由层，
 * 比在每个控制器里各写一遍鉴权可靠得多。</p>
 */
@Configuration(proxyBeanMethods = false)
public class WebMvcConfiguration implements WebMvcConfigurer {

    private final MpSessionTokenPort mpSessionTokenPort;

    public WebMvcConfiguration(MpSessionTokenPort mpSessionTokenPort) {
        this.mpSessionTokenPort = mpSessionTokenPort;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new PermissionInterceptor())
            .addPathPatterns("/api/**")
            .excludePathPatterns("/api/v1/public/**");
        registry.addInterceptor(new MpAuthInterceptor(mpSessionTokenPort))
            .addPathPatterns("/api/v1/public/orders", "/api/v1/public/orders/*/status");
    }
}
