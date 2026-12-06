package io.github.wxmc.adapter.wechat.http;

/**
 * 传输层失败（连接失败、读超时、TLS 校验失败、响应超过上限）。
 *
 * <p>单独成一个异常类型而不用 {@code IOException}：调用方需要据此判断"可重试"，
 * 而 {@code ChannelException} 属于 domain 契约，不该被 transport 包直接依赖出循环；
 * 由上层（{@code WechatApiCaller} / {@code BillDownloader}）翻译成
 * 带 {@code retryable} 标记的 {@code ChannelException}。</p>
 *
 * <p>{@code channelCode} 只用于告警聚合，不含 URL 与报文，避免日志泄露敏感数据。</p>
 */
public class WechatHttpTransportException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String channelCode;
    private final boolean retryable;

    public WechatHttpTransportException(String channelCode, String message, boolean retryable, Throwable cause) {
        super(message, cause);
        this.channelCode = channelCode;
        this.retryable = retryable;
    }

    public String channelCode() {
        return channelCode;
    }

    public boolean retryable() {
        return retryable;
    }
}
