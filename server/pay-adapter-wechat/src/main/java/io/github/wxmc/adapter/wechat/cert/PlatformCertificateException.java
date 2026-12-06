package io.github.wxmc.adapter.wechat.cert;

import io.github.wxmc.domain.channel.ChannelException;

/**
 * 平台证书相关的类型化失败。
 *
 * <p>为什么单独分类：这三种情况的处置完全不同，混成一个 {@code RuntimeException} 会让
 * 值班同学只能"重启试试"：</p>
 * <ul>
 *   <li>{@link Reason#NOT_FOUND}：证书列表里没有该序列号，多半是"微信刚轮换 + 我们还没拉到"，
 *       也可能是有人拿旧序列号伪造回调；</li>
 *   <li>{@link Reason#FETCH_FAILED}：拉证书失败（网络/微信 5xx），属可重试；</li>
 *   <li>{@link Reason#INVALID_CERTIFICATE}：拉回来的内容解不开或解析不了，属配置/密钥错误，不可重试。</li>
 * </ul>
 */
public class PlatformCertificateException extends ChannelException {

    private static final long serialVersionUID = 1L;

    private final Reason reason;

    public PlatformCertificateException(Reason reason, String message, boolean retryable, Throwable cause) {
        super(message, reason.channelCode(), retryable, cause);
        this.reason = reason;
    }

    public PlatformCertificateException(Reason reason, String message, boolean retryable) {
        this(reason, message, retryable, null);
    }

    public Reason reason() {
        return reason;
    }

    /** 失败分类，同时决定 {@code channelCode}（便于告警按码聚合）。 */
    public enum Reason {

        NOT_FOUND("PLATFORM_CERT_NOT_FOUND"),
        FETCH_FAILED("PLATFORM_CERT_FETCH_FAILED"),
        INVALID_CERTIFICATE("PLATFORM_CERT_INVALID");

        private final String channelCode;

        Reason(String channelCode) {
            this.channelCode = channelCode;
        }

        public String channelCode() {
            return channelCode;
        }
    }
}
