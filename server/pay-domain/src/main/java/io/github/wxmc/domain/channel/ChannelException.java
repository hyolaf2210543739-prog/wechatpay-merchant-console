package io.github.wxmc.domain.channel;

import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;

/**
 * 渠道交互失败（网络、验签、业务拒绝）。
 *
 * <p>始终携带"该错误是否可重试"这一判断：
 * 支付类系统最常见的资损来源就是"把不可重试的错误重试了"（例如退款参数错误反复重发）。</p>
 */
public class ChannelException extends DomainException {

    private static final long serialVersionUID = 1L;

    private final transient boolean retryable;
    private final String channelCode;

    public ChannelException(String message, String channelCode, boolean retryable) {
        super(ErrorCodes.ORDER_CHANNEL_ERROR, message);
        this.channelCode = channelCode;
        this.retryable = retryable;
    }

    public ChannelException(String message, String channelCode, boolean retryable, Throwable cause) {
        super(ErrorCodes.ORDER_CHANNEL_ERROR, message, cause);
        this.channelCode = channelCode;
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }

    public String channelCode() {
        return channelCode;
    }
}
