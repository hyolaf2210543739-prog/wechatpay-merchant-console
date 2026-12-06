package io.github.wxmc.adapter.wechat.http;

/**
 * HTTP 传输接缝（唯一允许访问网络的抽象）。
 *
 * <p>所有微信支付调用与账单下载都必须经过这个接口，理由有三条：</p>
 * <ol>
 *   <li><b>可测</b>：测试用记忆型 Mock 实现，`mvn verify` 绝不产生真实外网请求；</li>
 *   <li><b>TLS 统一</b>：生产实现是唯一持有 {@code java.net.http.HttpClient} 的地方，
 *       只使用 JDK 默认的 {@code SSLContext}（即校验证书链与主机名），
 *       从代码结构上排除"某处偷偷 trustAll"（企划书 11.4）；</li>
 *   <li><b>留痕</b>：请求/响应对象不可变，便于在拦截层做脱敏日志与耗时统计。</li>
 * </ol>
 */
public interface WechatHttpClient {

    /**
     * 执行请求。
     *
     * @throws WechatHttpTransportException 网络层失败（连接失败、超时、TLS 失败）；属于可重试语义
     */
    WechatHttpResponse execute(WechatHttpRequest request);
}
