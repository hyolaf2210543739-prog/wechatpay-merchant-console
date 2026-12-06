package io.github.wxmc.application.fake;

import io.github.wxmc.application.port.ChannelRegistry;
import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.PayChannel;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.util.ArrayList;
import java.util.List;

/**
 * 渠道解析 Fake：默认返回同一台 {@link FakeChannel}，可切换成"商户证书缺失"这类失败。
 */
public final class FakeChannelRegistry implements ChannelRegistry {

    private final PayChannel channel;
    /** 为 true 时模拟"该商户还没有可用证书/密钥，无法构造渠道客户端"。 */
    public boolean failOnResolve;
    public final List<String> resolved = new ArrayList<>();

    public FakeChannelRegistry(PayChannel channel) {
        this.channel = channel;
    }

    @Override
    public PayChannel resolve(ChannelType type, long merchantId, String appId, String subAppId) {
        resolved.add(merchantId + ":" + appId + ":" + subAppId);
        if (failOnResolve) {
            throw new DomainException(ErrorCodes.CERT_EXPIRED, "商户证书未配置，无法构造渠道客户端");
        }
        return channel;
    }
}
