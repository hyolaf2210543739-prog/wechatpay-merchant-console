package io.github.wxmc.application.port;

import io.github.wxmc.domain.channel.ChannelType;
import io.github.wxmc.domain.channel.PayChannel;

/**
 * 渠道解析端口：按商户与渠道类型取出可用的 {@link PayChannel} 实现。
 *
 * <p>实现负责用该商户的证书/密钥构造渠道客户端，并做本地缓存；
 * 应用层只依赖接口，P2 接支付宝时零改动（企划书 16.2）。</p>
 */
public interface ChannelRegistry {

    PayChannel resolve(ChannelType channel, long merchantId, String appId, String subAppId);
}
