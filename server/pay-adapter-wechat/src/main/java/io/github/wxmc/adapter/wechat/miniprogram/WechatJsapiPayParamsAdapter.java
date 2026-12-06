package io.github.wxmc.adapter.wechat.miniprogram;

import com.wechat.pay.java.core.util.PemUtil;
import io.github.wxmc.adapter.wechat.credential.MerchantCredentialProvider;
import io.github.wxmc.adapter.wechat.credential.WechatMerchantCredential;
import io.github.wxmc.application.port.JsapiPayParamsPort;
import io.github.wxmc.application.support.MiniProgramPaySigner;
import io.github.wxmc.domain.channel.ChannelException;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@code wx.requestPayment} 参数生成（{@link JsapiPayParamsPort} 的微信侧实现）。
 *
 * <p><b>职责边界</b>：签名算法与待签名串拼接复用应用层的
 * {@link MiniProgramPaySigner}（协议细节只有一份实现），本类只负责两件事：</p>
 * <ol>
 *   <li>通过 {@link MerchantCredentialProvider} 拿到已解封的商户私钥 PEM——
 *       解封与审计由 bootstrap 用 {@code SecretCipher} 完成，适配层不接触 KEK；</li>
 *   <li>把 PEM 转成 {@link PrivateKey} 并注入时钟（时间戳由调用方的时钟决定，
 *       便于测试与多实例时间一致性排查）。</li>
 * </ol>
 *
 * <p><b>关于"用后清零"</b>：JVM 的 {@code PrivateKey}/{@code String} 无法可靠擦除
 * （会被 GC 复制、字符串可能进字符串常量池），因此这里的做法是<b>绝不缓存、绝不复制</b>：
 * 每个调用现场解析、现场使用，用完不再持有任何引用。真正的清零
 * （{@code Arrays.fill}）发生在 SecretCipher 处理字节数组那一层，
 * 这也是本项目"解密只在内存短暂存在"的落地方式。</p>
 *
 * <p>本类是 Spring 组件：bootstrap 需要提供 {@link MerchantCredentialProvider} 与
 * {@code Clock} 两个 Bean（{@link MiniProgramPaySigner} 由本类自行实例化，无外部依赖）。</p>
 */
@Component
public final class WechatJsapiPayParamsAdapter implements JsapiPayParamsPort {

    private static final Logger LOG = LoggerFactory.getLogger(WechatJsapiPayParamsAdapter.class);

    private final MerchantCredentialProvider credentialProvider;
    private final Clock clock;
    private final MiniProgramPaySigner paySigner;

    /**
     * 容器使用的构造器（另一个重载供测试注入可控时钟/签名器）。
     *
     * <p>显式标注 {@code @Autowired} 是必要的：两个构造器都能被满足时，
     * Spring 无法自行选择，会报 "No default constructor found" 让整个应用起不来。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired
    public WechatJsapiPayParamsAdapter(MerchantCredentialProvider credentialProvider, Clock clock) {
        this(credentialProvider, clock, new MiniProgramPaySigner());
    }

    /** 允许注入自定义签名器（测试可固定随机串，便于逐字节比对）。 */
    public WechatJsapiPayParamsAdapter(MerchantCredentialProvider credentialProvider, Clock clock,
                                       MiniProgramPaySigner paySigner) {
        this.credentialProvider = Objects.requireNonNull(credentialProvider, "credentialProvider");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.paySigner = Objects.requireNonNull(paySigner, "paySigner");
    }

    @Override
    public Map<String, String> buildPayParams(long merchantId, String appId, String prepayId) {
        if (appId == null || appId.isBlank()) {
            throw new ChannelException("appId 不能为空", "PARAM_ERROR", false);
        }
        if (prepayId == null || prepayId.isBlank()) {
            throw new ChannelException("prepayId 不能为空", "PARAM_ERROR", false);
        }
        WechatMerchantCredential credential = credentialProvider.load(merchantId);
        PrivateKey privateKey = parsePrivateKey(merchantId, credential);
        // 现场解析、现场使用：方法返回后不再持有任何密钥引用（JVM 无法强清零，见类注释）。
        Map<String, String> params = paySigner.buildPayParams(appId, prepayId, privateKey,
            clock.instant().getEpochSecond());
        LOG.debug("已生成小程序支付参数 merchantId={} appId={}", merchantId, appId);
        return params;
    }

    private static PrivateKey parsePrivateKey(long merchantId, WechatMerchantCredential credential) {
        try {
            return PemUtil.loadPrivateKeyFromString(credential.privateKeyPem());
        } catch (RuntimeException ex) {
            // 不打印 PEM，只说明哪个商户的私钥无法解析。
            LOG.error("小程序支付参数签名失败：商户私钥解析失败 merchantId={}", merchantId);
            throw new ChannelException("商户 API 私钥解析失败", "CREDENTIAL_INVALID", false, ex);
        }
    }
}
