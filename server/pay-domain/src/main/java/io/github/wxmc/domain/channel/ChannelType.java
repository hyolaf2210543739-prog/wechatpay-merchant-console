package io.github.wxmc.domain.channel;

/**
 * 支付渠道。P2 会在这里新增 ALIPAY / UNIONPAY，业务层不应感知差异（企划书 16.2）。
 */
public enum ChannelType {

    WECHAT_PAY("微信支付");

    private final String label;

    ChannelType(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
