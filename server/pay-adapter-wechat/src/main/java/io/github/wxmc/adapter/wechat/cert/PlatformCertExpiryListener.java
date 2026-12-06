package io.github.wxmc.adapter.wechat.cert;

import java.time.Duration;

/**
 * 平台证书到期/拉取失败的告警钩子。
 *
 * <p>企划书 11.3 要求"证书过期告警"，但告警通道（Prometheus 指标、钉钉、短信）属于基础设施，
 * 适配层不该依赖它们。这里只留一个回调口子，由 bootstrap 注入实现去打点/告警。</p>
 *
 * <p>实现必须<b>快速返回且不抛异常</b>：回调发生在验签主链路上，
 * 告警系统抖动不该让支付回调变慢。本类的默认实现 {@link #noop()} 什么都不做。</p>
 */
public interface PlatformCertExpiryListener {

    /** 证书将在窗口内到期（默认 7 天）。 */
    void onExpiringSoon(long merchantId, PlatformCertificate certificate, Duration remaining);

    /** 证书已过期（此时新回调验签必然失败，属 P0）。 */
    void onExpired(long merchantId, PlatformCertificate certificate);

    /** 拉取证书失败（微信侧可用性或网络问题）。 */
    void onRefreshFailed(long merchantId, RuntimeException cause);

    /** 空实现：不需要告警时用它，避免各处写 {@code null} 判断。 */
    static PlatformCertExpiryListener noop() {
        return new PlatformCertExpiryListener() {
            @Override
            public void onExpiringSoon(long merchantId, PlatformCertificate certificate, Duration remaining) {
                // 无操作
            }

            @Override
            public void onExpired(long merchantId, PlatformCertificate certificate) {
                // 无操作
            }

            @Override
            public void onRefreshFailed(long merchantId, RuntimeException cause) {
                // 无操作
            }
        };
    }
}
