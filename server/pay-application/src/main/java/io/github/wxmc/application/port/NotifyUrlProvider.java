package io.github.wxmc.application.port;

/**
 * 回调地址提供端口。
 *
 * <p><b>为什么必须由服务端决定而不接受前端传入</b>：
 * {@code notify_url} 会作为参数发到微信侧，是典型的 SSRF / 回调劫持入口
 * （企划书 11.6 A10）。前端能指定回调地址，等于让前端决定"钱到账后通知谁"。</p>
 */
public interface NotifyUrlProvider {

    /**
     * 该商户的回调地址（域名来自部署配置，路径携带商户标识用于路由）。
     */
    String forMerchant(long merchantId);
}
