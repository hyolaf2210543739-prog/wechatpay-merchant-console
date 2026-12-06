package io.github.wxmc.adapter.wechat.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 生产 HTTP 实现的安全边界测试。
 *
 * <p>这套用例<b>故意不访问网络</b>：它验证的是"最容易写错、且写错就致命"的入口校验——
 * 明文 http 一律拒绝（企划书 11.4：支付类请求必须 https）、非法 URL 拒绝、
 * 响应体上限参数必须为正。真正的发送路径由联调环境验证；
 * 业务逻辑全部通过 {@code WechatHttpClient} 接口用 Mock 覆盖。</p>
 */
class JdkWechatHttpClientTest {

    private final JdkWechatHttpClient client = new JdkWechatHttpClient(Duration.ofSeconds(1),
        Duration.ofSeconds(1), 1024);

    @Test
    @DisplayName("明文 http 请求被拒绝（绝不把支付报文发到非 TLS 通道）")
    void plain_http_is_rejected() {
        WechatHttpRequest request = WechatHttpRequest.get("http://api.mch.weixin.qq.com/v3/certificates", Map.of());

        assertThatThrownBy(() -> client.execute(request))
            .isInstanceOfSatisfying(WechatHttpTransportException.class, ex -> {
                assertThat(ex.retryable()).isFalse();
                assertThat(ex.getMessage()).contains("https");
            });
    }

    @Test
    @DisplayName("非法 URL 被拒绝")
    void invalid_url_is_rejected() {
        WechatHttpRequest request = new WechatHttpRequest(WechatHttpMethod.GET, "::not-a-url::", Map.of(), new byte[0]);

        assertThatThrownBy(() -> client.execute(request))
            .isInstanceOf(WechatHttpTransportException.class);
    }

    @Test
    @DisplayName("响应体上限必须为正数（防止把堆内存打满的配置错误）")
    void invalid_max_response_bytes_is_rejected() {
        assertThatThrownBy(() -> new JdkWechatHttpClient(Duration.ofSeconds(1), Duration.ofSeconds(1), 0))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("请求对象不可变且日志形态不泄露报文")
    void request_value_object_is_safe_for_logging() {
        byte[] body = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);
        WechatHttpRequest request = WechatHttpRequest.post(
            "https://api.mch.weixin.qq.com/v3/refund/domestic/refunds",
            Map.of("Authorization", "WECHATPAY2-SHA256-RSA2048 ..."), body);

        assertThat(request.toString()).contains("POST").contains("7B").doesNotContain("{\"a\":1}");
        assertThat(request.header("authorization")).as("头名大小写不敏感").isNotNull();
    }
}
