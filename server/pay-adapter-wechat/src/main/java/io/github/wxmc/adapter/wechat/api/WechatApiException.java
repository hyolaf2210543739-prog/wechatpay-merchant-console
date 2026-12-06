package io.github.wxmc.adapter.wechat.api;

import io.github.wxmc.domain.channel.ChannelException;

/**
 * 类型化的渠道失败（比 {@link ChannelException} 多带 HTTP 状态与微信 err_code）。
 *
 * <p>为什么要额外携带 {@code wechatCode}/{@code requestId}：出事时值班同学的第一句话是
 * "微信回的是什么码、Request-ID 是多少"。如果只抛一句"渠道错误"，要么去翻全量日志，
 * 要么只能重跑一次碰运气。{@code channelCode} 统一填微信的 err_code（或 {@code HTTP_5XX} 这类
 * 传输层标识），便于按码聚合告警。</p>
 */
public class WechatApiException extends ChannelException {

    private static final long serialVersionUID = 1L;

    private final int httpStatus;
    private final String wechatCode;
    private final String wechatMessage;
    private final String requestId;

    public WechatApiException(String message, int httpStatus, String wechatCode, String wechatMessage,
                              String requestId, boolean retryable, Throwable cause) {
        super(message, channelCodeOf(wechatCode, httpStatus), retryable, cause);
        this.httpStatus = httpStatus;
        this.wechatCode = wechatCode;
        this.wechatMessage = wechatMessage;
        this.requestId = requestId;
    }

    public int httpStatus() {
        return httpStatus;
    }

    /** 微信 err_code（例如 {@code PARAM_ERROR}）；纯传输层失败时为 null。 */
    public String wechatCode() {
        return wechatCode;
    }

    public String wechatMessage() {
        return wechatMessage;
    }

    public String requestId() {
        return requestId;
    }

    /** 是否属于"商户配置/参数问题"（需要人工介入，重试无用）。 */
    public boolean configurationProblem() {
        return !retryable() && httpStatus >= 400 && httpStatus < 500;
    }

    private static String channelCodeOf(String wechatCode, int httpStatus) {
        if (wechatCode != null && !wechatCode.isBlank()) {
            return wechatCode;
        }
        return httpStatus > 0 ? "HTTP_" + httpStatus : "TRANSPORT_ERROR";
    }
}
