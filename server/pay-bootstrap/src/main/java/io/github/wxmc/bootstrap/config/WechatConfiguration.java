package io.github.wxmc.bootstrap.config;

import io.github.wxmc.adapter.wechat.WechatChannelRegistry;
import io.github.wxmc.adapter.wechat.WechatPaySettings;
import io.github.wxmc.adapter.wechat.auth.AccessTokenManager;
import io.github.wxmc.adapter.wechat.cert.PlatformCertExpiryListener;
import io.github.wxmc.adapter.wechat.cert.PlatformCertManager;
import io.github.wxmc.adapter.wechat.cert.WechatPlatformCertFetcher;
import io.github.wxmc.adapter.wechat.credential.MerchantCredentialProvider;
import io.github.wxmc.adapter.wechat.credential.WechatCredentialCache;
import io.github.wxmc.adapter.wechat.credential.WechatMerchantCredential;
import io.github.wxmc.adapter.wechat.http.JdkWechatHttpClient;
import io.github.wxmc.adapter.wechat.http.WechatHttpClient;
import io.github.wxmc.adapter.wechat.miniprogram.MiniProgramSecretProvider;
import io.github.wxmc.application.port.ChannelRegistry;
import io.github.wxmc.application.port.LockRegistry;
import io.github.wxmc.application.port.MerchantCertRepository;
import io.github.wxmc.application.port.MerchantRepository;
import io.github.wxmc.application.port.MerchantSecretRepository;
import io.github.wxmc.application.port.PlatformCertPort;
import io.github.wxmc.application.port.SecretCipher;
import io.github.wxmc.domain.channel.ChannelException;
import io.github.wxmc.domain.merchant.Merchant;
import io.github.wxmc.domain.merchant.MerchantCert;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 微信支付适配层装配（唯一接触商户私钥/APIv3 密钥明文的地方）。
 *
 * <p>这里的职责很明确：<b>把"库里存的密文"变成"适配层要的明文凭据"</b>，
 * 并且每次解密都经过 {@link SecretCipher}（它负责记账与限流）。
 * 适配层本身不知道数据库长什么样，这也保证了依赖方向：bootstrap → adapter → application → domain。</p>
 */
@Configuration(proxyBeanMethods = false)
public class WechatConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(WechatConfiguration.class);

    /** 商户凭据：私钥从 merchant_cert 解封，APIv3 密钥/AppSecret 从 merchant 解封。 */
    @Bean
    public MerchantCredentialProvider merchantCredentialProvider(MerchantRepository merchants,
                                                                 MerchantCertRepository certs,
                                                                 MerchantSecretRepository secrets,
                                                                 SecretCipher cipher) {
        return merchantId -> {
            Merchant merchant = merchants.findById(merchantId)
                .orElseThrow(() -> new ChannelException("商户不存在: " + merchantId, "MERCHANT_NOT_FOUND", false));
            MerchantCert cert = certs.findActiveByMerchant(merchantId)
                .orElseThrow(() -> new ChannelException("商户未配置有效证书: " + merchant.merchantNo(),
                    "CERT_MISSING", false));
            String privateKeyPem = cipher.open(cert.privateKeySecret());
            String apiV3Key = secrets.findApiV3Key(merchantId).map(cipher::open)
                .orElseThrow(() -> new ChannelException("商户未配置 APIv3 密钥: " + merchant.merchantNo(),
                    "API_V3_KEY_MISSING", false));
            String appSecret = secrets.findAppSecret(merchantId).map(cipher::open).orElse(null);
            try {
                return new WechatMerchantCredential(merchantId, merchant.merchantNo(), merchant.type(),
                    cert.serialNo(), privateKeyPem, apiV3Key, merchant.appId(), appSecret);
            } finally {
                // 明文私钥只在构造凭据的瞬间存在；凭据对象内部持有的那份由适配层负责生命周期
                privateKeyPem = "";
            }
        };
    }

    /**
     * 小程序 AppSecret：优先取商户表里的密文；未配置时回退到环境变量映射
     * （单商户演示场景方便，生产建议写入商户表）。
     */
    @Bean
    public MiniProgramSecretProvider miniProgramSecretProvider(MerchantRepository merchants,
                                                               MerchantSecretRepository secrets,
                                                               SecretCipher cipher,
                                                               @Value("${wxmc.miniprogram.app-secrets:}")
                                                               String appSecretsConfig) {
        java.util.Map<String, String> configSecrets = parseAppSecrets(appSecretsConfig);
        return appId -> {
            if (appId == null || appId.isBlank()) {
                throw new ChannelException("缺少 appid", "PARAM_ERROR", false);
            }
            // 先按商户 appId 找库里的密文
            Optional<Merchant> merchant = merchants.findAllActive().stream()
                .filter(item -> appId.equals(item.appId()) || appId.equals(item.subAppId()))
                .findFirst();
            if (merchant.isPresent()) {
                Optional<String> fromDb = secrets.findAppSecret(merchant.orElseThrow().id()).map(cipher::open);
                if (fromDb.isPresent()) {
                    return fromDb.orElseThrow();
                }
            }
            String fallback = configSecrets.get(appId);
            if (fallback == null || fallback.isBlank()) {
                throw new ChannelException("未配置该 appid 的 AppSecret: " + maskAppId(appId),
                    "APP_SECRET_MISSING", false);
            }
            return fallback;
        };
    }

    @Bean
    public WechatPaySettings wechatPaySettings(
        @Value("${wxmc.wechat.pay.api-base-url:https://api.mch.weixin.qq.com}") String apiBaseUrl,
        @Value("${wxmc.wechat.pay.token-base-url:https://api.weixin.qq.com}") String tokenBaseUrl,
        @Value("${wxmc.wechat.pay.user-agent:wxmc-wechat-adapter/0.1.0}") String userAgent,
        @Value("${wxmc.wechat.pay.connect-timeout:5s}") Duration connectTimeout,
        @Value("${wxmc.wechat.pay.request-timeout:15s}") Duration requestTimeout,
        @Value("${wxmc.wechat.pay.max-response-bytes:33554432}") int maxResponseBytes,
        @Value("${wxmc.wechat.pay.notify-timestamp-tolerance:5m}") Duration notifyTolerance,
        @Value("${wxmc.wechat.pay.platform-cert-min-refresh-interval:30s}") Duration certMinRefresh,
        @Value("${wxmc.wechat.pay.platform-cert-expiry-warning-window:7d}") Duration certWarnWindow,
        @Value("${wxmc.wechat.pay.channel-cache-ttl:10m}") Duration channelCacheTtl,
        @Value("${wxmc.wechat.pay.credential-cache-ttl:10m}") Duration credentialCacheTtl) {
        return WechatPaySettings.builder()
            .apiBaseUrl(apiBaseUrl)
            .tokenBaseUrl(tokenBaseUrl)
            .userAgent(userAgent)
            .connectTimeout(connectTimeout)
            .requestTimeout(requestTimeout)
            .maxResponseBytes(maxResponseBytes)
            .notifyTimestampTolerance(notifyTolerance)
            .platformCertMinRefreshInterval(certMinRefresh)
            .platformCertExpiryWarningWindow(certWarnWindow)
            .channelCacheTtl(channelCacheTtl)
            .credentialCacheTtl(credentialCacheTtl)
            .build();
    }

    @Bean(destroyMethod = "")
    public WechatHttpClient wechatHttpClient(WechatPaySettings settings) {
        return new JdkWechatHttpClient(settings.connectTimeout(), settings.requestTimeout(),
            settings.maxResponseBytes());
    }

    /**
     * 带缓存的凭据提供者。
     *
     * <p>标 {@code @Primary}：它既是 {@link MerchantCredentialProvider} 的装饰器，
     * 又比原始提供者更适合被各处注入（解密是慢操作、且要减少审计噪音）。
     * 不标会导致容器里出现两个同类型 Bean，注入点直接启动失败。</p>
     */
    @Bean
    @org.springframework.context.annotation.Primary
    public WechatCredentialCache wechatCredentialCache(MerchantCredentialProvider provider,
                                                       WechatPaySettings settings, Clock clock) {
        return new WechatCredentialCache(provider, settings.credentialCacheTtl(), clock);
    }

    @Bean
    public WechatPlatformCertFetcher wechatPlatformCertFetcher(WechatCredentialCache credentials,
                                                               WechatHttpClient httpClient,
                                                               WechatPaySettings settings, Clock clock) {
        return new WechatPlatformCertFetcher(credentials, httpClient, settings, clock);
    }

    @Bean
    public PlatformCertExpiryListener platformCertExpiryListener() {
        return new LoggingCertExpiryListener();
    }

    /**
     * 平台证书到期/刷新失败只做日志分级（P2/P1/P0）。
     *
     * <p>做成静态命名类而不是匿名类：匿名类会隐式捕获外部配置对象的引用，
     * 在长生命周期的单例里持有它没有必要，也会让 SpotBugs 提示 SIC 类问题。</p>
     */
    private static final class LoggingCertExpiryListener implements PlatformCertExpiryListener {

        @Override
        public void onExpiringSoon(long merchantId,
                                   io.github.wxmc.adapter.wechat.cert.PlatformCertificate cert,
                                   Duration remaining) {
            LOG.warn("微信平台证书即将到期（P2）merchantId={} serial={} 剩余={}", merchantId,
                mask(cert.serialNo()), remaining);
        }

        @Override
        public void onExpired(long merchantId, io.github.wxmc.adapter.wechat.cert.PlatformCertificate cert) {
            LOG.error("微信平台证书已过期（P1）：验签会失败 merchantId={} serial={}", merchantId,
                mask(cert.serialNo()));
        }

        @Override
        public void onRefreshFailed(long merchantId, RuntimeException cause) {
            LOG.error("微信平台证书刷新失败 merchantId={}", merchantId, cause);
        }
    }

    @Bean
    public PlatformCertManager platformCertManager(WechatPlatformCertFetcher fetcher, WechatPaySettings settings,
                                                   Clock clock, PlatformCertExpiryListener listener) {
        return new PlatformCertManager(fetcher, clock, settings.platformCertMinRefreshInterval(),
            settings.platformCertExpiryWarningWindow(), listener);
    }

    @Bean
    public ChannelRegistry channelRegistry(WechatCredentialCache credentials, WechatHttpClient httpClient,
                                           PlatformCertManager certManager, WechatPaySettings settings,
                                           Clock clock) {
        return new WechatChannelRegistry(credentials, httpClient, certManager, settings, clock);
    }

    @Bean
    public AccessTokenManager accessTokenManager(WechatHttpClient httpClient, LockRegistry lockRegistry,
                                                 WechatPaySettings settings, Clock clock) {
        return new AccessTokenManager(httpClient, lockRegistry, settings, clock);
    }

    /**
     * 平台证书只读视图（管理端"证书运维"页用）。
     *
     * <p>数据源就是适配层内存缓存——不额外落库，避免出现"库里的证书和实际用于验签的证书不一致"
     * 这种最难排查的状态。</p>
     */
    @Bean
    public PlatformCertPort platformCertPort(MerchantRepository merchants, PlatformCertManager certManager) {
        return new CachedPlatformCertPort(merchants, certManager);
    }

    /**
     * 平台证书只读视图（管理端"证书运维"页用）。
     *
     * <p>数据源就是适配层内存缓存——不额外落库，避免出现"库里的证书和实际用于验签的证书不一致"
     * 这种最难排查的状态。</p>
     */
    private static final class CachedPlatformCertPort implements PlatformCertPort {

        private final MerchantRepository merchants;
        private final PlatformCertManager certManager;

        CachedPlatformCertPort(MerchantRepository merchants, PlatformCertManager certManager) {
            this.merchants = merchants;
            this.certManager = certManager;
        }

        @Override
        public List<PlatformCertView> list() {
            List<PlatformCertView> views = new ArrayList<>();
            Instant now = Instant.now();
            for (Merchant merchant : merchants.findAllActive()) {
                for (io.github.wxmc.adapter.wechat.cert.PlatformCertificate cert
                    : certManager.cachedCertificates(merchant.id())) {
                    views.add(new PlatformCertView(cert.serialNo(), cert.notBefore(), cert.notAfter(),
                        cert.notAfter().isAfter(now)));
                }
            }
            return views;
        }

        @Override
        public int refreshNow() {
            int refreshed = 0;
            for (Merchant merchant : merchants.findAllActive()) {
                try {
                    certManager.refresh(merchant.id());
                    refreshed++;
                } catch (RuntimeException ex) {
                    LOG.warn("平台证书刷新失败 merchantId={}", merchant.id(), ex);
                }
            }
            return refreshed;
        }
    }

    private static java.util.Map<String, String> parseAppSecrets(String raw) {
        java.util.Map<String, String> map = new java.util.LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String item : raw.split(",")) {
            String[] parts = item.trim().split(":", 2);
            if (parts.length == 2 && !parts[0].isBlank()) {
                map.put(parts[0].trim(), parts[1].trim());
            }
        }
        return map;
    }

    private static String mask(String value) {
        if (value == null || value.length() < 8) {
            return "***";
        }
        return value.substring(0, 4) + "****" + value.substring(value.length() - 4);
    }

    private static String maskAppId(String appId) {
        return mask(appId);
    }

    /** 供单元测试断言配置解析逻辑。 */
    static java.util.Map<String, String> appSecretsOf(String raw) {
        return parseAppSecrets(raw);
    }

}
