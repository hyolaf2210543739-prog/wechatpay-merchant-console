package io.github.wxmc.adapter.wechat.miniprogram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.support.MockWechatHttpClient;
import io.github.wxmc.application.port.MiniProgramSessionPort.SessionResult;
import io.github.wxmc.domain.channel.ChannelException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 小程序登录态交换测试（{@code /sns/jscode2session}）。
 *
 * <p>要防的两类事故：</p>
 * <ol>
 *   <li>把 {@code code} 一次性错误当成系统故障反复重试（日志噪音 + 掩盖真实故障）；</li>
 *   <li>{@code session_key} 泄露到日志/响应（等于交出用户数据解密能力，企划书 10.7）。</li>
 * </ol>
 */
class WechatMiniProgramSessionClientTest {

    private static final String APP_ID = "wx8888888888888888";
    private static final String APP_SECRET = "app-secret-not-a-real-one";

    private final MockWechatHttpClient http = new MockWechatHttpClient();

    @Test
    @DisplayName("成功：解析 openid/unionid/session_key，且请求参数正确")
    void exchanges_code_successfully() {
        http.enqueueJson("{\"openid\":\"oUpF8uMuAJO_M2pxb1Q9zNjWeS6o\",\"unionid\":\"uNionId1234567890\","
            + "\"session_key\":\"session-key-value\"}");

        SessionResult result = client().exchange(APP_ID, "code-123");

        assertThat(result.appId()).isEqualTo(APP_ID);
        assertThat(result.openid()).isEqualTo("oUpF8uMuAJO_M2pxb1Q9zNjWeS6o");
        assertThat(result.unionid()).isEqualTo("uNionId1234567890");
        assertThat(result.sessionKey()).isEqualTo("session-key-value");
        String url = http.lastRequest().url();
        assertThat(url).contains("/sns/jscode2session")
            .contains("appid=" + APP_ID)
            .contains("js_code=code-123")
            .contains("grant_type=authorization_code");
    }

    @Test
    @DisplayName("没有 unionid 时返回 null（未绑定开放平台的正常情况）")
    void unionid_is_optional() {
        http.enqueueJson("{\"openid\":\"oUpF8uMuAO\",\"session_key\":\"sk\"}");

        SessionResult result = client().exchange(APP_ID, "code-123");

        assertThat(result.openid()).isEqualTo("oUpF8uMuAO");
        assertThat(result.unionid()).isNull();
    }

    @Test
    @DisplayName("code 无效（40029）：不可重试，errcode 进入 channelCode")
    void invalid_code_is_not_retryable() {
        http.enqueueJson("{\"errcode\":40029,\"errmsg\":\"invalid code\"}");

        assertThatThrownBy(() -> client().exchange(APP_ID, "bad-code"))
            .isInstanceOfSatisfying(ChannelException.class, ex -> {
                assertThat(ex.retryable()).isFalse();
                assertThat(ex.channelCode()).isEqualTo("MINIPROGRAM_40029");
            });
    }

    @Test
    @DisplayName("code 已被使用（40163）：不可重试")
    void used_code_is_not_retryable() {
        http.enqueueJson("{\"errcode\":40163,\"errmsg\":\"code been used\"}");

        assertThatThrownBy(() -> client().exchange(APP_ID, "used-code"))
            .isInstanceOfSatisfying(ChannelException.class, ex -> {
                assertThat(ex.retryable()).isFalse();
                assertThat(ex.channelCode()).isEqualTo("MINIPROGRAM_40163");
            });
    }

    @Test
    @DisplayName("频率限制（45009）：不可重试（重试只会加剧限流）")
    void frequency_limited_is_not_retryable() {
        http.enqueueJson("{\"errcode\":45009,\"errmsg\":\"reach max api daily quota limit\"}");

        assertThatThrownBy(() -> client().exchange(APP_ID, "code-123"))
            .isInstanceOfSatisfying(ChannelException.class,
                ex -> assertThat(ex.retryable()).isFalse());
    }

    @Test
    @DisplayName("系统繁忙（-1）：可重试")
    void system_busy_is_retryable() {
        http.enqueueJson("{\"errcode\":-1,\"errmsg\":\"system error\"}");

        assertThatThrownBy(() -> client().exchange(APP_ID, "code-123"))
            .isInstanceOfSatisfying(ChannelException.class, ex -> assertThat(ex.retryable()).isTrue());
    }

    @Test
    @DisplayName("响应缺少 openid：拒绝（不允许拿空身份建单）")
    void response_without_openid_is_rejected() {
        http.enqueueJson("{\"session_key\":\"sk\"}");

        assertThatThrownBy(() -> client().exchange(APP_ID, "code-123"))
            .isInstanceOfSatisfying(ChannelException.class,
                ex -> assertThat(ex.channelCode()).isEqualTo("MINIPROGRAM_MISSING_OPENID"));
    }

    @Test
    @DisplayName("网络失败可重试、HTTP 5xx 可重试")
    void transport_and_server_errors_are_retryable() {
        http.enqueueTransportFailure("NETWORK_TIMEOUT", true);
        assertThatThrownBy(() -> client().exchange(APP_ID, "code-123"))
            .isInstanceOfSatisfying(ChannelException.class, ex -> assertThat(ex.retryable()).isTrue());

        http.enqueueStatus(502, "");
        assertThatThrownBy(() -> client().exchange(APP_ID, "code-123"))
            .isInstanceOfSatisfying(ChannelException.class, ex -> assertThat(ex.retryable()).isTrue());
    }

    @Test
    @DisplayName("appId / code 为空：本地拒绝，不发请求")
    void blank_inputs_are_rejected() {
        assertThatThrownBy(() -> client().exchange("", "code"))
            .isInstanceOf(ChannelException.class);
        assertThatThrownBy(() -> client().exchange(APP_ID, " "))
            .isInstanceOf(ChannelException.class);
        assertThat(http.callCount()).isZero();
    }

    @Test
    @DisplayName("日志脱敏：openid 只保留前 6 位")
    void openid_is_masked_in_logs() {
        assertThat(WechatMiniProgramSessionClient.mask("oUpF8uMuAJO_M2pxb1Q9zNjWeS6o")).isEqualTo("oUpF8u***");
        assertThat(WechatMiniProgramSessionClient.mask("short")).isEqualTo("short***");
        assertThat(WechatMiniProgramSessionClient.mask(null)).isEqualTo("-");
    }

    private WechatMiniProgramSessionClient client() {
        return new WechatMiniProgramSessionClient(appId -> APP_SECRET, http, WechatPaySettings.defaults());
    }
}
