package io.github.wxmc.adapter.wechat.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wxmc.adapter.wechat.http.WechatHttpTransportException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * 错误分类矩阵（可重试 / 不可重试）。
 *
 * <p>这是资金系统最需要"钉死"的一张表：把 {@code PARAM_ERROR} 的退款重试三次 = 三次无效请求；
 * 把 5xx 当成终态 = 钱扣了单没成。用参数化测试把每个码的分类固定下来，
 * 以后新增错误码必须显式补一行，而不是靠记忆。</p>
 */
class WechatErrorMapperTest {

    @ParameterizedTest(name = "{0} / HTTP {1} → 可重试={2}")
    @CsvSource({
        "SYSTEM_ERROR, 500, true",
        "SYSTEM_ERROR, 400, true",
        "FREQUENCY_LIMITED, 429, true",
        "RATE_LIMIT_EXCEEDED, 429, true",
        "INTERNAL_ERROR, 500, true",
        ", 503, true",
        ", 429, true",
        ", 408, true",
        "PARAM_ERROR, 400, false",
        "APPID_MCHID_NOT_MATCH, 400, false",
        "NOT_ENOUGH, 403, false",
        "MCH_NOT_EXISTS, 400, false",
        "ORDER_CLOSED, 400, false",
        "ORDER_PAID, 400, false",
        "SIGN_ERROR, 401, false",
        ", 401, false",
        ", 404, false"
    })
    @DisplayName("HTTP 状态 + 微信 err_code 的可重试判定矩阵")
    void retryable_matrix(String wechatCode, int httpStatus, boolean expectedRetryable) {
        String body = wechatCode == null ? "" : "{\"code\":\"" + wechatCode + "\",\"message\":\"m\"}";

        WechatApiException exception = WechatErrorMapper.fromResponse(httpStatus, body, "req-1");

        assertThat(exception.retryable()).isEqualTo(expectedRetryable);
        assertThat(exception.httpStatus()).isEqualTo(httpStatus);
        assertThat(exception.wechatCode()).isEqualTo(wechatCode);
    }

    @Test
    @DisplayName("错误消息带 Request-ID 与排查提示（便于值班一次定位）")
    void message_carries_request_id_and_hint() {
        WechatApiException exception = WechatErrorMapper.fromResponse(400,
            "{\"code\":\"APPID_MCHID_NOT_MATCH\",\"message\":\"appid and mchid not match\"}", "REQ-123");

        assertThat(exception.getMessage())
            .contains("APPID_MCHID_NOT_MATCH")
            .contains("requestId=REQ-123")
            .contains("sub_appid");
        assertThat(exception.requestId()).isEqualTo("REQ-123");
        assertThat(exception.configurationProblem()).isTrue();
    }

    @Test
    @DisplayName("微信错误码大小写不敏感")
    void error_code_is_case_insensitive() {
        assertThat(WechatErrorMapper.isRetryableCode("system_error")).isTrue();
        assertThat(WechatErrorMapper.isRetryableCode("ParAm_Error")).isFalse();
        assertThat(WechatErrorMapper.isRetryableCode(null)).isFalse();
    }

    @Test
    @DisplayName("响应体不是 JSON 时保留截断片段，不丢状态码信息")
    void non_json_body_is_truncated() {
        String longBody = "<html>" + "x".repeat(1_000) + "</html>";

        WechatApiException exception = WechatErrorMapper.fromResponse(502, longBody, null);

        assertThat(exception.wechatCode()).isNull();
        assertThat(exception.channelCode()).isEqualTo("HTTP_502");
        assertThat(exception.getMessage()).contains("...").hasSizeLessThan(800);
        assertThat(exception.retryable()).isTrue();
    }

    @Test
    @DisplayName("传输层失败：保留可重试性与错误码")
    void transport_failure_maps_to_retryable() {
        WechatHttpTransportException cause = new WechatHttpTransportException("NETWORK_TIMEOUT",
            "请求微信支付超时", true, null);

        WechatApiException exception = WechatErrorMapper.transport(cause);

        assertThat(exception.retryable()).isTrue();
        assertThat(exception.httpStatus()).isZero();
        assertThat(exception.channelCode()).isEqualTo("TRANSPORT_ERROR");
        assertThat(exception.getMessage()).contains("网络失败");
    }

    @Test
    @DisplayName("应答验签失败：不可重试，必须人工确认证书链")
    void response_signature_failure_is_not_retryable() {
        WechatApiException exception = WechatErrorMapper.responseSignatureInvalid("serial=S1");

        assertThat(exception.retryable()).isFalse();
        assertThat(exception.channelCode()).isEqualTo("RESPONSE_SIGNATURE_INVALID");
        assertThat(exception.getMessage()).contains("serial=S1");
    }
}
