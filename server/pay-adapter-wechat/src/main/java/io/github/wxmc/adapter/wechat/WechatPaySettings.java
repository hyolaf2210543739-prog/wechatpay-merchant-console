package io.github.wxmc.adapter.wechat;

import java.time.Duration;

/**
 * 微信支付适配层的运行参数（构造器注入，不依赖 Spring 的 {@code @Value}）。
 *
 * <p>为什么做成不可变配置对象而不是散落的 {@code @Value}：
 * 适配层的每个组件都只从这一个对象取参数，测试可以用 {@code builder()} 构造出
 * "超时 1 秒、证书提前 30 天告警"等极端组合，不需要启动 Spring 容器。</p>
 *
 * <p>所有值都有安全默认值，配置向后兼容（企划书 16.5：新增项必须有默认值）。</p>
 */
public final class WechatPaySettings {

    /** 微信支付 APIv3 正式域名。 */
    public static final String DEFAULT_API_BASE_URL = "https://api.mch.weixin.qq.com";
    /** 小程序/公众号 access_token 接口域名（注意与支付域名不同）。 */
    public static final String DEFAULT_TOKEN_BASE_URL = "https://api.weixin.qq.com";

    private final String apiBaseUrl;
    private final String tokenBaseUrl;
    private final String userAgent;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final int maxResponseBytes;
    private final Duration notifyTimestampTolerance;
    private final Duration platformCertMinRefreshInterval;
    private final Duration platformCertExpiryWarningWindow;
    private final Duration channelCacheTtl;
    private final Duration credentialCacheTtl;

    private WechatPaySettings(Builder builder) {
        this.apiBaseUrl = trimTrailingSlash(builder.apiBaseUrl);
        this.tokenBaseUrl = trimTrailingSlash(builder.tokenBaseUrl);
        this.userAgent = builder.userAgent;
        this.connectTimeout = builder.connectTimeout;
        this.requestTimeout = builder.requestTimeout;
        this.maxResponseBytes = builder.maxResponseBytes;
        this.notifyTimestampTolerance = builder.notifyTimestampTolerance;
        this.platformCertMinRefreshInterval = builder.platformCertMinRefreshInterval;
        this.platformCertExpiryWarningWindow = builder.platformCertExpiryWarningWindow;
        this.channelCacheTtl = builder.channelCacheTtl;
        this.credentialCacheTtl = builder.credentialCacheTtl;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 生产默认值。 */
    public static WechatPaySettings defaults() {
        return builder().build();
    }

    public String apiBaseUrl() {
        return apiBaseUrl;
    }

    public String tokenBaseUrl() {
        return tokenBaseUrl;
    }

    public String userAgent() {
        return userAgent;
    }

    public Duration connectTimeout() {
        return connectTimeout;
    }

    public Duration requestTimeout() {
        return requestTimeout;
    }

    public int maxResponseBytes() {
        return maxResponseBytes;
    }

    /**
     * 回调时间戳容差。固定 5 分钟（企划书 11.8 第 3 步），做成可配置只为测试与
     * 时间同步异常时的临时排查，生产不应调大：窗口越大，重放窗口越大。
     */
    public Duration notifyTimestampTolerance() {
        return notifyTimestampTolerance;
    }

    /** 两次"未知序列号强制刷新"之间的最小间隔，防止伪造回调打爆微信证书接口。 */
    public Duration platformCertMinRefreshInterval() {
        return platformCertMinRefreshInterval;
    }

    /** 平台证书到期告警窗口（默认 7 天，对应附录 C 的 P1）。 */
    public Duration platformCertExpiryWarningWindow() {
        return platformCertExpiryWarningWindow;
    }

    /** 渠道客户端本地缓存 TTL：证书/密钥轮换后最多这么久生效。 */
    public Duration channelCacheTtl() {
        return channelCacheTtl;
    }

    public Duration credentialCacheTtl() {
        return credentialCacheTtl;
    }

    private static String trimTrailingSlash(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("baseUrl 不能为空");
        }
        String trimmed = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        if (!trimmed.startsWith("https://")) {
            throw new IllegalArgumentException("微信支付地址必须是 https: " + value);
        }
        return trimmed;
    }

    /** 可变构建器（不用 Lombok，保持"无魔法"的可审查性）。 */
    public static final class Builder {

        private String apiBaseUrl = DEFAULT_API_BASE_URL;
        private String tokenBaseUrl = DEFAULT_TOKEN_BASE_URL;
        private String userAgent = "wxmc-wechat-adapter/0.1.0";
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration requestTimeout = Duration.ofSeconds(15);
        private int maxResponseBytes = 32 * 1024 * 1024;
        private Duration notifyTimestampTolerance = Duration.ofMinutes(5);
        private Duration platformCertMinRefreshInterval = Duration.ofSeconds(30);
        private Duration platformCertExpiryWarningWindow = Duration.ofDays(7);
        private Duration channelCacheTtl = Duration.ofMinutes(10);
        private Duration credentialCacheTtl = Duration.ofMinutes(10);

        private Builder() {
        }

        public Builder apiBaseUrl(String value) {
            this.apiBaseUrl = value;
            return this;
        }

        public Builder tokenBaseUrl(String value) {
            this.tokenBaseUrl = value;
            return this;
        }

        public Builder userAgent(String value) {
            this.userAgent = value;
            return this;
        }

        public Builder connectTimeout(Duration value) {
            this.connectTimeout = value;
            return this;
        }

        public Builder requestTimeout(Duration value) {
            this.requestTimeout = value;
            return this;
        }

        public Builder maxResponseBytes(int value) {
            this.maxResponseBytes = value;
            return this;
        }

        public Builder notifyTimestampTolerance(Duration value) {
            this.notifyTimestampTolerance = value;
            return this;
        }

        public Builder platformCertMinRefreshInterval(Duration value) {
            this.platformCertMinRefreshInterval = value;
            return this;
        }

        public Builder platformCertExpiryWarningWindow(Duration value) {
            this.platformCertExpiryWarningWindow = value;
            return this;
        }

        public Builder channelCacheTtl(Duration value) {
            this.channelCacheTtl = value;
            return this;
        }

        public Builder credentialCacheTtl(Duration value) {
            this.credentialCacheTtl = value;
            return this;
        }

        public WechatPaySettings build() {
            return new WechatPaySettings(this);
        }
    }
}
